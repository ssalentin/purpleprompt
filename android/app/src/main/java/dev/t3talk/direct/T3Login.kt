package dev.t3talk.direct

import dev.t3talk.Problem
import dev.t3talk.security.DeviceCredentials
import dev.t3talk.security.ServerUrlValidator
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Native Android OAuth 2.1 + PKCE (S256) login flow for T3 Code MCP endpoints.
 *
 * Designed to run blocking I/O on a worker thread with no Android `Context` dependency:
 * 1. [begin] validates the `/mcp` endpoint, discovers RFC 9728 / RFC 8414 metadata strictly on
 *    the same origin, binds a permissionless `127.0.0.1` loopback callback socket on an ephemeral
 *    port with a random path, registers a public PKCE client, and returns the browser
 *    authorization URL (with explicit RFC 8707 `resource` and without restricting user-selected
 *    rights so T3 Connect and self-hosted approval UIs can grant any level including `full-access`).
 * 2. [finish] waits within a bounded total TTL for the loopback browser callback, validates the
 *    `Host` header, random path, `state`, and RFC 9207 `iss`, exchanges the code + PKCE verifier
 *    at the same-origin token endpoint, replies with static no-cache no-script HTML, and returns
 *    [DeviceCredentials].
 * 3. [cancel] is thread-safe and immediately stops active HTTP calls and closes loopback sockets.
 */
internal class T3Login internal constructor(
    httpClient: OkHttpClient = defaultClient,
    private val totalTtlMs: Long = DEFAULT_TOTAL_TTL_MS,
    private val clientReadTimeoutMs: Int = DEFAULT_CLIENT_READ_TIMEOUT_MS,
    private val clientName: String = DEFAULT_CLIENT_NAME,
) {
    private val client: OkHttpClient = hardenClient(httpClient)

    private val lock = Any()
    private var phase: Phase = Phase.IDLE
    private var activeCall: Call? = null
    private var listenerSocket: ServerSocket? = null
    private var activeClientSocket: Socket? = null
    private var pending: PendingSession? = null

    private enum class Phase {
        IDLE,
        BEGINNING,
        AWAITING_CALLBACK,
        FINISHING,
        DONE,
        CANCELLED,
    }

    private class PendingSession(
        val canonicalMcpUrl: String,
        val origin: String,
        val issuer: String,
        val issRequired: Boolean,
        val tokenEndpoint: String,
        val clientId: String,
        val redirectUri: String,
        val callbackPath: String,
        val localPort: Int,
        val codeVerifier: String,
        val state: String,
        val deadlineNanos: Long,
    )

    private data class DiscoveryMetadata(
        val canonicalMcpUrl: String,
        val origin: String,
        val issuer: String,
        val issRequired: Boolean,
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        val registrationEndpoint: String?,
        val revocationEndpoint: String?,
    )

    private data class ParsedCallbackRequest(
        val method: String,
        val rawPath: String,
        val rawQuery: String?,
        val hostHeader: String?,
        val httpVersion: String,
    )

    /**
     * Prepares a T3 MCP OAuth login for [url] and returns the browser authorization URL.
     *
     * @throws Problem with a sanitized German message on validation, network, protocol, timeout,
     *   or cancellation failure.
     */
    fun begin(url: String): String {
        checkNotCancelled()
        val canonicalMcpUrl = canonical(url)
        val origin = canonicalOrigin(canonicalMcpUrl)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTtlMs.coerceAtLeast(1L))

        synchronized(lock) {
            when (phase) {
                Phase.IDLE -> phase = Phase.BEGINNING
                Phase.CANCELLED -> throw cancelledProblem()
                else -> throw Problem("state", "Die Anmeldung läuft bereits oder ist abgeschlossen.")
            }
        }

        var boundSocket: ServerSocket? = null
        try {
            val metadata = discover(
                canonicalMcpUrl = canonicalMcpUrl,
                origin = origin,
                requireRegistration = true,
                deadlineNanos = deadlineNanos,
            )
            val registrationEndpoint = metadata.registrationEndpoint
                ?: throw Problem("oauth_discovery", "Dieser T3-Server unterstützt keine App-Anmeldung.")

            checkNotCancelled()

            val socket = bindLoopbackSocket()
            boundSocket = socket
            val localPort = socket.localPort
            if (localPort !in 1..65535) {
                throw Problem("network", "Lokaler Anmelde-Port konnte nicht geöffnet werden.")
            }
            val callbackPath = "$CALLBACK_PATH_PREFIX${randomBase64Url(CALLBACK_PATH_RANDOM_BYTES)}"
            val redirectUri = "http://127.0.0.1:$localPort$callbackPath"

            synchronized(lock) {
                if (phase == Phase.CANCELLED) {
                    closeQuietly(socket)
                    boundSocket = null
                    throw cancelledProblem()
                }
                listenerSocket = socket
            }

            val clientId = registerClient(
                registrationEndpoint = registrationEndpoint,
                redirectUri = redirectUri,
                deadlineNanos = deadlineNanos,
            )

            val codeVerifier = randomBase64Url(PKCE_VERIFIER_RANDOM_BYTES)
            val codeChallenge = sha256Base64Url(codeVerifier)
            val state = randomBase64Url(STATE_RANDOM_BYTES)

            // Intentionally omit `scope` on the authorization request: in T3 v0.1.15 the user
            // selects the access level (from read-only up to full-access) in T3's own approval UI,
            // and metadata `scopes_supported` only lists read/operate while full-access grants more.
            val authorizeUrl = buildAuthorizationUrl(
                authorizationEndpoint = metadata.authorizationEndpoint,
                expectedOrigin = origin,
                clientId = clientId,
                redirectUri = redirectUri,
                codeChallenge = codeChallenge,
                state = state,
                resource = canonicalMcpUrl,
            )

            val session = PendingSession(
                canonicalMcpUrl = canonicalMcpUrl,
                origin = origin,
                issuer = metadata.issuer,
                issRequired = metadata.issRequired,
                tokenEndpoint = metadata.tokenEndpoint,
                clientId = clientId,
                redirectUri = redirectUri,
                callbackPath = callbackPath,
                localPort = localPort,
                codeVerifier = codeVerifier,
                state = state,
                deadlineNanos = deadlineNanos,
            )

            synchronized(lock) {
                if (phase == Phase.CANCELLED) {
                    closeQuietly(listenerSocket)
                    listenerSocket = null
                    boundSocket = null
                    throw cancelledProblem()
                }
                pending = session
                phase = Phase.AWAITING_CALLBACK
                boundSocket = null
            }

            return authorizeUrl
        } catch (t: Throwable) {
            closeQuietly(boundSocket)
            cleanupAfterFailure(markCancelled = false)
            if (isCancelled()) throw cancelledProblem()
            throw sanitizeFailure(t)
        }
    }

    /**
     * Waits for the loopback browser callback, validates it, exchanges the authorization code for
     * a bearer token, and returns [DeviceCredentials].
     *
     * @throws Problem with a sanitized German message on denial, validation, timeout, cancellation,
     *   or token exchange failure.
     */
    fun finish(): DeviceCredentials {
        val session: PendingSession
        val server: ServerSocket
        synchronized(lock) {
            when (phase) {
                Phase.AWAITING_CALLBACK -> {
                    session = pending
                        ?: throw Problem("state", "Die Anmeldung wurde nicht gestartet.")
                    server = listenerSocket
                        ?: throw Problem("state", "Der lokale Anmelde-Listener ist nicht aktiv.")
                    phase = Phase.FINISHING
                }
                Phase.CANCELLED -> throw cancelledProblem()
                Phase.IDLE, Phase.BEGINNING ->
                    throw Problem("state", "Die Anmeldung wurde noch nicht gestartet.")
                Phase.FINISHING, Phase.DONE ->
                    throw Problem("state", "Die Anmeldung wurde bereits abgeschlossen.")
            }
        }

        var responseSocket: Socket? = null
        try {
            val (clientSocket, callbackParams) = awaitCallback(server, session)
            responseSocket = clientSocket

            val callbackState = callbackParams["state"]
            if (callbackState == null || !constantTimeEquals(callbackState, session.state)) {
                writeHtmlQuietly(clientSocket, 400, "Bad Request", HTML_ERROR)
                throw Problem(
                    "oauth_state",
                    "Die Sicherheitsprüfung der Anmeldung ist fehlgeschlagen. Bitte starte die Anmeldung erneut.",
                )
            }

            val callbackIss = callbackParams["iss"]
            if (session.issRequired && callbackIss == null) {
                writeHtmlQuietly(clientSocket, 400, "Bad Request", HTML_ERROR)
                throw Problem(
                    "oauth_issuer",
                    "Der Anmeldeserver konnte nicht eindeutig bestätigt werden. Bitte starte die Anmeldung erneut.",
                )
            }
            if (callbackIss != null && callbackIss != session.issuer) {
                writeHtmlQuietly(clientSocket, 400, "Bad Request", HTML_ERROR)
                throw Problem(
                    "oauth_issuer",
                    "Der Anmeldeserver stimmt nicht mit dem Zielserver überein.",
                )
            }

            val oauthError = callbackParams["error"]
            if (oauthError != null) {
                if (oauthError == "access_denied") {
                    writeHtmlQuietly(clientSocket, 400, "Bad Request", HTML_DENIED)
                    throw Problem("oauth_denied", "Die Anmeldung wurde in T3 abgelehnt.")
                }
                writeHtmlQuietly(clientSocket, 400, "Bad Request", HTML_ERROR)
                throw Problem("oauth_error", "T3 konnte die Anmeldung nicht freigeben. Bitte versuche es erneut.")
            }

            val authCode = callbackParams["code"]
            if (authCode == null || !isValidCredentialToken(authCode, MAX_AUTH_CODE_LENGTH)) {
                writeHtmlQuietly(clientSocket, 400, "Bad Request", HTML_ERROR)
                throw Problem("oauth_callback", "T3 hat keinen gültigen Anmeldecode zurückgegeben.")
            }

            val accessToken = try {
                exchangeCode(session, authCode)
            } catch (e: Throwable) {
                if (!isCancelled()) {
                    writeHtmlQuietly(clientSocket, 502, "Bad Gateway", HTML_ERROR)
                }
                throw e
            }

            writeHtmlQuietly(clientSocket, 200, "OK", HTML_SUCCESS)
            return DeviceCredentials(
                baseUrl = session.canonicalMcpUrl,
                token = accessToken,
                direct = true,
            )
        } catch (t: Throwable) {
            if (isCancelled()) throw cancelledProblem()
            throw sanitizeFailure(t)
        } finally {
            closeQuietly(responseSocket)
            clearActiveClientSocket(responseSocket)
            closeAndFinalize(markDone = true)
        }
    }

    /**
     * Thread-safely aborts any active discovery, callback wait, or token exchange and closes all
     * loopback sockets immediately. Safe to call from any thread and safe to call repeatedly.
     */
    fun cancel() {
        val callToCancel: Call?
        val serverToClose: ServerSocket?
        val clientToClose: Socket?
        synchronized(lock) {
            if (phase == Phase.CANCELLED) return
            phase = Phase.CANCELLED
            callToCancel = activeCall
            activeCall = null
            serverToClose = listenerSocket
            listenerSocket = null
            clientToClose = activeClientSocket
            activeClientSocket = null
            pending = null
        }
        try {
            callToCancel?.cancel()
        } catch (_: Throwable) {
        }
        closeQuietly(clientToClose)
        closeQuietly(serverToClose)
    }

    override fun toString(): String = "T3Login(phase=$phase)"

    private fun awaitCallback(
        server: ServerSocket,
        session: PendingSession,
    ): Pair<Socket, Map<String, String>> {
        val expectedHost = "127.0.0.1:${session.localPort}"
        var strayRequests = 0

        while (true) {
            checkNotCancelled()
            val remainingMs = remainingMillis(session.deadlineNanos)
            if (remainingMs <= 0L) {
                throw Problem("timeout", "Die Anmeldung ist abgelaufen. Bitte starte sie erneut.")
            }
            if (strayRequests >= MAX_STRAY_REQUESTS) {
                throw Problem("oauth_callback", "Zu viele ungültige lokale Anfragen während der Anmeldung.")
            }

            try {
                server.soTimeout = remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } catch (e: IOException) {
                if (isCancelled()) throw cancelledProblem()
                throw Problem("network", "Lokaler Anmelde-Listener wurde unterbrochen.")
            }

            val socket = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                if (isCancelled()) throw cancelledProblem()
                throw Problem("timeout", "Die Anmeldung ist abgelaufen. Bitte starte sie erneut.")
            } catch (_: IOException) {
                if (isCancelled()) throw cancelledProblem()
                throw Problem("network", "Lokaler Anmelde-Listener wurde unterbrochen.")
            }

            var keepOpen = false
            try {
                registerActiveClientSocket(socket)
                val readRemainingMs = remainingMillis(session.deadlineNanos)
                if (readRemainingMs <= 0L) {
                    writePlainQuietly(socket, 408, "Request Timeout", "Request Timeout\n")
                    throw Problem("timeout", "Die Anmeldung ist abgelaufen. Bitte starte sie erneut.")
                }
                socket.soTimeout = minOf(clientReadTimeoutMs.toLong(), readRemainingMs)
                    .coerceAtLeast(1L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()

                val parsed = readCallbackRequest(socket.getInputStream())
                if (parsed == null) {
                    strayRequests++
                    writePlainQuietly(socket, 400, "Bad Request", "Bad Request\n")
                    continue
                }

                // Reject mismatched/missing Host headers before inspecting path to block DNS rebinding.
                val hostOk = when {
                    parsed.hostHeader != null -> parsed.hostHeader.equals(expectedHost, ignoreCase = true)
                    parsed.httpVersion == "HTTP/1.0" -> true
                    else -> false
                }
                if (!hostOk) {
                    strayRequests++
                    writePlainQuietly(socket, 400, "Bad Request", "Bad Request\n")
                    continue
                }

                // Ignore unrelated loopback probes (such as /favicon.ico) without aborting login.
                if (!constantTimeEquals(parsed.rawPath, session.callbackPath)) {
                    strayRequests++
                    writePlainQuietly(socket, 404, "Not Found", "Not Found\n")
                    continue
                }

                if (parsed.method != "GET") {
                    strayRequests++
                    writePlainQuietly(
                        socket = socket,
                        status = 405,
                        reason = "Method Not Allowed",
                        body = "Method Not Allowed\n",
                        extraHeaders = "Allow: GET\r\n",
                    )
                    continue
                }

                // Expected random callback path reached: close listener immediately (one-shot).
                closeListenerSocket()

                val params = parseStrictQuery(parsed.rawQuery)
                if (params == null) {
                    writeHtmlQuietly(socket, 400, "Bad Request", HTML_ERROR)
                    throw Problem("oauth_callback", "Ungültige Antwort vom Anmeldeserver.")
                }

                keepOpen = true
                return socket to params
            } catch (e: SocketTimeoutException) {
                if (isCancelled()) throw cancelledProblem()
                if (remainingMillis(session.deadlineNanos) <= 0L) {
                    throw Problem("timeout", "Die Anmeldung ist abgelaufen. Bitte starte sie erneut.")
                }
                // A slow or half-open stray local connection should not abort the real callback.
                strayRequests++
            } finally {
                if (!keepOpen) {
                    closeQuietly(socket)
                    clearActiveClientSocket(socket)
                }
            }
        }
    }

    private fun discover(
        canonicalMcpUrl: String,
        origin: String,
        requireRegistration: Boolean,
        deadlineNanos: Long,
    ): DiscoveryMetadata {
        val prm = fetchProtectedResourceMetadata(canonicalMcpUrl, origin, deadlineNanos)

        val resourceRaw = prm.str("resource")
            ?: throw Problem("oauth_discovery", "Ungültige OAuth-Metadaten des T3-Servers.")
        val resourceCanonical = try {
            canonical(resourceRaw)
        } catch (_: Problem) {
            throw Problem("oauth_discovery", "Die gemeldete MCP-Ressource ist ungültig.")
        }
        if (resourceCanonical != canonicalMcpUrl) {
            throw Problem("oauth_discovery", "Die gemeldete MCP-Ressource passt nicht zur Server-Adresse.")
        }

        val bearerMethods = prm.opt("bearer_methods_supported")
        if (bearerMethods != null && bearerMethods !== JSONObject.NULL) {
            val methods = (bearerMethods as? JSONArray)?.stringList()
                ?: throw Problem("oauth_discovery", "Ungültige OAuth-Metadaten des T3-Servers.")
            if ("header" !in methods) {
                throw Problem("oauth_discovery", "Der T3-Server unterstützt keine Bearer-Anmeldung im Header.")
            }
        }

        val authServers = (prm.opt("authorization_servers") as? JSONArray)?.stringList()
            ?.takeIf { it.isNotEmpty() }
            ?: throw Problem("oauth_discovery", "Der T3-Server nennt keinen Anmeldeserver.")
        val authServer = validateSameOriginEndpoint(authServers[0], origin)
        val asPath = authServer.substring(origin.length)
        val asMetadataUrl = "$origin/.well-known/oauth-authorization-server$asPath"

        val asMeta = executeJsonRequest(
            request = Request.Builder()
                .url(asMetadataUrl.toHttpUrl())
                .get()
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .build(),
            expectedOrigin = origin,
            acceptedStatuses = setOf(200),
            deadlineNanos = deadlineNanos,
            errorCode = "oauth_discovery",
            errorMessage = "OAuth-Metadaten des T3-Servers konnten nicht geladen werden.",
        )

        val rawIssuer = asMeta.str("issuer")
            ?: throw Problem("oauth_discovery", "OAuth-Metadaten enthalten keinen Aussteller.")
        val canonicalIssuer = validateSameOriginEndpoint(rawIssuer, origin)
        if (rawIssuer != canonicalIssuer || canonicalIssuer != authServer) {
            throw Problem("oauth_origin", "Der Aussteller des Anmeldeservers stimmt nicht überein.")
        }

        val authorizationEndpoint = validateSameOriginEndpoint(
            asMeta.str("authorization_endpoint")
                ?: throw Problem("oauth_discovery", "OAuth-Metadaten enthalten keinen Anmelde-Endpunkt."),
            origin,
        )
        val tokenEndpoint = validateSameOriginEndpoint(
            asMeta.str("token_endpoint")
                ?: throw Problem("oauth_discovery", "OAuth-Metadaten enthalten keinen Token-Endpunkt."),
            origin,
        )

        val registrationRaw = asMeta.opt("registration_endpoint")
        val registrationEndpoint = when {
            registrationRaw == null || registrationRaw === JSONObject.NULL -> {
                if (requireRegistration) {
                    throw Problem("oauth_discovery", "Dieser T3-Server unterstützt keine dynamische Client-Registrierung.")
                }
                null
            }
            registrationRaw is String -> validateSameOriginEndpoint(registrationRaw, origin)
            else -> throw Problem("oauth_discovery", "Ungültiger Registrierungs-Endpunkt in den OAuth-Metadaten.")
        }

        val revocationRaw = asMeta.opt("revocation_endpoint")
        val revocationEndpoint = when {
            revocationRaw == null || revocationRaw === JSONObject.NULL -> null
            revocationRaw is String -> validateSameOriginEndpoint(revocationRaw, origin)
            else -> throw Problem("oauth_discovery", "Ungültiger Widerrufs-Endpunkt in den OAuth-Metadaten.")
        }

        val responseTypes = (asMeta.opt("response_types_supported") as? JSONArray)?.stringList()
            ?: throw Problem("oauth_discovery", "OAuth-Metadaten enthalten keine unterstützten Antworttypen.")
        if ("code" !in responseTypes) {
            throw Problem("oauth_discovery", "Der T3-Server unterstützt keinen Authorization-Code-Ablauf.")
        }

        val grantTypesRaw = asMeta.opt("grant_types_supported")
        if (grantTypesRaw != null && grantTypesRaw !== JSONObject.NULL) {
            val grantTypes = (grantTypesRaw as? JSONArray)?.stringList()
                ?: throw Problem("oauth_discovery", "Ungültige Grant-Typen in den OAuth-Metadaten.")
            if ("authorization_code" !in grantTypes) {
                throw Problem("oauth_discovery", "Der T3-Server unterstützt keinen authorization_code-Grant.")
            }
        }

        val challengeMethods = (asMeta.opt("code_challenge_methods_supported") as? JSONArray)?.stringList()
            ?: throw Problem("oauth_discovery", "Der T3-Server kündigt kein PKCE (S256) an.")
        if ("S256" !in challengeMethods) {
            throw Problem("oauth_discovery", "Der T3-Server unterstützt kein PKCE mit S256.")
        }

        val authMethodsRaw = asMeta.opt("token_endpoint_auth_methods_supported")
        if (authMethodsRaw != null && authMethodsRaw !== JSONObject.NULL) {
            val authMethods = (authMethodsRaw as? JSONArray)?.stringList()
                ?: throw Problem("oauth_discovery", "Ungültige Client-Auth-Methoden in den OAuth-Metadaten.")
            if ("none" !in authMethods) {
                throw Problem("oauth_discovery", "Der T3-Server unterstützt keine öffentlichen Clients ohne Geheimnis.")
            }
        }

        val issSupportedRaw = asMeta.opt("authorization_response_iss_parameter_supported")
        val issRequired = when {
            issSupportedRaw == null || issSupportedRaw === JSONObject.NULL -> false
            issSupportedRaw is Boolean -> issSupportedRaw
            else -> throw Problem("oauth_discovery", "Ungültiges iss-Feld in den OAuth-Metadaten.")
        }

        return DiscoveryMetadata(
            canonicalMcpUrl = canonicalMcpUrl,
            origin = origin,
            issuer = canonicalIssuer,
            issRequired = issRequired,
            authorizationEndpoint = authorizationEndpoint,
            tokenEndpoint = tokenEndpoint,
            registrationEndpoint = registrationEndpoint,
            revocationEndpoint = revocationEndpoint,
        )
    }

    private fun fetchProtectedResourceMetadata(
        canonicalMcpUrl: String,
        origin: String,
        deadlineNanos: Long,
    ): JSONObject {
        val mcpPath = canonicalMcpUrl.substring(origin.length)
        val candidates = listOf(
            "$origin/.well-known/oauth-protected-resource$mcpPath",
            "$origin/.well-known/oauth-protected-resource",
        )
        val tried = HashSet<String>(4)

        for (candidate in candidates) {
            tried.add(candidate)
            val result = tryFetchOptionalMetadataJson(candidate, origin, deadlineNanos)
            if (result != null) return result
        }

        // RFC 9728 §5.1 fallback: unauthenticated probe of /mcp for WWW-Authenticate resource_metadata.
        val challengedUrl = probeResourceMetadataHeader(canonicalMcpUrl, origin, deadlineNanos)
        if (challengedUrl != null && tried.add(challengedUrl)) {
            val result = tryFetchOptionalMetadataJson(challengedUrl, origin, deadlineNanos)
            if (result != null) return result
        }

        throw Problem(
            "oauth_discovery",
            "Diese Adresse stellt keine gültige T3-MCP-Anmeldung bereit.",
        )
    }

    private fun tryFetchOptionalMetadataJson(
        url: String,
        expectedOrigin: String,
        deadlineNanos: Long,
    ): JSONObject? {
        val request = Request.Builder()
            .url(url.toHttpUrl())
            .get()
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .build()
        return executeCall(request, expectedOrigin, deadlineNanos) { response ->
            val code = response.code
            if (code in 300..399) {
                throw Problem("redirect", "Unerwartete Weiterleitung bei der OAuth-Erkennung.")
            }
            if (code == 404) {
                return@executeCall null
            }
            if (code != 200) {
                throw Problem("oauth_discovery", "Der T3-Server hat die OAuth-Erkennung abgelehnt.")
            }
            parseJsonBody(response, "oauth_discovery", "Ungültige OAuth-Metadaten des T3-Servers.")
        }
    }

    private fun probeResourceMetadataHeader(
        canonicalMcpUrl: String,
        expectedOrigin: String,
        deadlineNanos: Long,
    ): String? {
        val request = Request.Builder()
            .url(canonicalMcpUrl.toHttpUrl())
            .get()
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .build()
        return executeCall(request, expectedOrigin, deadlineNanos) { response ->
            val code = response.code
            if (code in 300..399) {
                throw Problem("redirect", "Unerwartete Weiterleitung am MCP-Endpunkt.")
            }
            if (code != 401) {
                return@executeCall null
            }
            for (header in response.headers("WWW-Authenticate")) {
                val extracted = extractResourceMetadataUrl(header) ?: continue
                return@executeCall validateSameOriginEndpoint(extracted, expectedOrigin)
            }
            null
        }
    }

    private fun registerClient(
        registrationEndpoint: String,
        redirectUri: String,
        deadlineNanos: Long,
    ): String {
        val payload = JSONObject()
            .put("client_name", clientName)
            .put("redirect_uris", JSONArray().put(redirectUri))
            .put("grant_types", JSONArray().put("authorization_code"))
            .put("response_types", JSONArray().put("code"))
            .put("token_endpoint_auth_method", "none")

        val request = Request.Builder()
            .url(registrationEndpoint.toHttpUrl())
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .build()

        val obj = executeJsonRequest(
            request = request,
            expectedOrigin = canonicalOrigin(registrationEndpoint),
            acceptedStatuses = setOf(200, 201),
            deadlineNanos = deadlineNanos,
            errorCode = "oauth_register",
            errorMessage = "Purple Prompt konnte nicht beim T3-Server registriert werden.",
        )

        val clientId = obj.str("client_id")
        if (clientId == null || !isValidCredentialToken(clientId, MAX_CLIENT_ID_LENGTH)) {
            throw Problem("oauth_register", "Der T3-Server hat keine gültige Client-Kennung zurückgegeben.")
        }

        val authMethod = obj.opt("token_endpoint_auth_method")
        if (authMethod != null && authMethod !== JSONObject.NULL) {
            if (authMethod !is String || authMethod != "none") {
                throw Problem("oauth_register", "Der T3-Server hat eine nicht unterstützte Client-Authentifizierung gewählt.")
            }
        }

        val returnedRedirects = obj.opt("redirect_uris")
        if (returnedRedirects != null && returnedRedirects !== JSONObject.NULL) {
            val uris = (returnedRedirects as? JSONArray)?.stringList()
                ?: throw Problem("oauth_register", "Ungültige Rücksprung-Adresse in der Client-Registrierung.")
            if (redirectUri !in uris) {
                throw Problem("oauth_register", "Der T3-Server hat die lokale Rücksprung-Adresse nicht bestätigt.")
            }
        }

        return clientId
    }

    private fun exchangeCode(session: PendingSession, authCode: String): String {
        val form = FormBody.Builder(StandardCharsets.UTF_8)
            .add("grant_type", "authorization_code")
            .add("code", authCode)
            .add("redirect_uri", session.redirectUri)
            .add("client_id", session.clientId)
            .add("code_verifier", session.codeVerifier)
            .add("resource", session.canonicalMcpUrl)
            .build()

        val request = Request.Builder()
            .url(session.tokenEndpoint.toHttpUrl())
            .post(form)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .build()

        val obj = executeJsonRequest(
            request = request,
            expectedOrigin = session.origin,
            acceptedStatuses = setOf(200),
            deadlineNanos = session.deadlineNanos,
            errorCode = "oauth_token",
            errorMessage = "Die Anmeldung konnte nicht abgeschlossen werden. Bitte versuche es erneut.",
            mapOAuthError = true,
        )

        val token = obj.str("access_token")
        if (token == null || !isValidCredentialToken(token, MAX_ACCESS_TOKEN_LENGTH)) {
            throw Problem("oauth_token", "Der T3-Server hat kein gültiges Zugangstoken zurückgegeben.")
        }

        val tokenType = obj.str("token_type")
        if (tokenType == null || !tokenType.equals("bearer", ignoreCase = true)) {
            throw Problem("oauth_token", "Der T3-Server hat einen nicht unterstützten Token-Typ zurückgegeben.")
        }

        val expiresInRaw = obj.opt("expires_in")
        if (expiresInRaw != null && expiresInRaw !== JSONObject.NULL) {
            val expiresIn = (expiresInRaw as? Number)?.toDouble()
            if (expiresIn == null || !expiresIn.isFinite() || expiresIn <= 0.0) {
                throw Problem("oauth_token", "Ungültige Gültigkeitsdauer in der Token-Antwort.")
            }
        }

        // Validate granted scope syntax without capping user-selected T3 access levels
        // (e.g. read-only, approval-required, auto, or full-access with settings/source-control scopes).
        val scopeRaw = obj.opt("scope")
        if (scopeRaw != null && scopeRaw !== JSONObject.NULL) {
            if (scopeRaw !is String || !isValidScopeString(scopeRaw)) {
                throw Problem("oauth_token", "Ungültige Berechtigungsangabe in der Token-Antwort.")
            }
        }

        return token
    }

    private fun executeJsonRequest(
        request: Request,
        expectedOrigin: String,
        acceptedStatuses: Set<Int>,
        deadlineNanos: Long,
        errorCode: String,
        errorMessage: String,
        mapOAuthError: Boolean = false,
    ): JSONObject = executeCall(request, expectedOrigin, deadlineNanos) { response ->
        val code = response.code
        if (code in 300..399) {
            throw Problem("redirect", "Unerwartete Weiterleitung vom T3-Server.")
        }
        if (code !in acceptedStatuses) {
            if (mapOAuthError) {
                val errObj = runCatching { parseJsonBody(response, errorCode, errorMessage) }.getOrNull()
                val oauthErr = errObj?.str("error")
                throw mapTokenError(oauthErr, code, errorCode, errorMessage)
            }
            if (code >= 500) {
                throw Problem("network", "Der T3-Server ist vorübergehend nicht erreichbar.")
            }
            throw Problem(errorCode, errorMessage)
        }
        parseJsonBody(response, errorCode, errorMessage)
    }

    private fun <T> executeCall(
        request: Request,
        expectedOrigin: String,
        deadlineNanos: Long,
        handle: (okhttp3.Response) -> T,
    ): T {
        verifyRequestOrigin(request, expectedOrigin)
        checkNotCancelled()

        val remainingMs = remainingMillis(deadlineNanos)
        if (remainingMs <= 0L) {
            throw Problem("timeout", "Die Anmeldung ist abgelaufen. Bitte starte sie erneut.")
        }

        val stepTimeoutMs = minOf(HTTP_STEP_TIMEOUT_MS, remainingMs).coerceAtLeast(1L)
        val stepClient = client.newBuilder()
            .callTimeout(stepTimeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(minOf(HTTP_CONNECT_TIMEOUT_MS, stepTimeoutMs), TimeUnit.MILLISECONDS)
            .readTimeout(minOf(HTTP_READ_TIMEOUT_MS, stepTimeoutMs), TimeUnit.MILLISECONDS)
            .writeTimeout(minOf(HTTP_WRITE_TIMEOUT_MS, stepTimeoutMs), TimeUnit.MILLISECONDS)
            .build()

        val call = stepClient.newCall(request)
        synchronized(lock) {
            if (phase == Phase.CANCELLED) {
                call.cancel()
                throw cancelledProblem()
            }
            activeCall = call
        }

        try {
            call.execute().use { response ->
                checkNotCancelled()
                return handle(response)
            }
        } catch (p: Problem) {
            if (isCancelled()) throw cancelledProblem()
            throw p
        } catch (e: SSLException) {
            if (isCancelled()) throw cancelledProblem()
            throw Problem("tls", "Die sichere Verbindung ist fehlgeschlagen. Serveradresse prüfen.")
        } catch (e: SocketTimeoutException) {
            if (isCancelled()) throw cancelledProblem()
            throw Problem("timeout", "Der T3-Server antwortet nicht rechtzeitig.")
        } catch (e: IOException) {
            if (isCancelled() || call.isCanceled()) throw cancelledProblem()
            if (remainingMillis(deadlineNanos) <= 0L) {
                throw Problem("timeout", "Der T3-Server antwortet nicht rechtzeitig.")
            }
            throw Problem("network", "Der T3-Server ist nicht erreichbar.")
        } finally {
            synchronized(lock) {
                if (activeCall === call) {
                    activeCall = null
                }
            }
        }
    }

    private fun registerActiveClientSocket(socket: Socket) {
        synchronized(lock) {
            if (phase == Phase.CANCELLED) {
                closeQuietly(socket)
                throw cancelledProblem()
            }
            activeClientSocket = socket
        }
    }

    private fun clearActiveClientSocket(socket: Socket?) {
        if (socket == null) return
        synchronized(lock) {
            if (activeClientSocket === socket) {
                activeClientSocket = null
            }
        }
    }

    private fun closeListenerSocket() {
        val socketToClose: ServerSocket?
        synchronized(lock) {
            socketToClose = listenerSocket
            listenerSocket = null
        }
        closeQuietly(socketToClose)
    }

    private fun cleanupAfterFailure(markCancelled: Boolean) {
        val serverToClose: ServerSocket?
        val clientToClose: Socket?
        synchronized(lock) {
            serverToClose = listenerSocket
            listenerSocket = null
            clientToClose = activeClientSocket
            activeClientSocket = null
            pending = null
            if (phase != Phase.CANCELLED) {
                phase = if (markCancelled) Phase.CANCELLED else Phase.DONE
            }
        }
        closeQuietly(clientToClose)
        closeQuietly(serverToClose)
    }

    private fun closeAndFinalize(markDone: Boolean) {
        val serverToClose: ServerSocket?
        val clientToClose: Socket?
        synchronized(lock) {
            serverToClose = listenerSocket
            listenerSocket = null
            clientToClose = activeClientSocket
            activeClientSocket = null
            pending = null
            if (markDone && phase != Phase.CANCELLED) {
                phase = Phase.DONE
            }
        }
        closeQuietly(clientToClose)
        closeQuietly(serverToClose)
    }

    private fun isCancelled(): Boolean = synchronized(lock) { phase == Phase.CANCELLED }

    private fun checkNotCancelled() {
        if (isCancelled()) throw cancelledProblem()
    }

    private fun sanitizeFailure(t: Throwable): Problem = when (t) {
        is Problem -> t
        is SSLException -> Problem("tls", "Die sichere Verbindung ist fehlgeschlagen. Serveradresse prüfen.")
        is SocketTimeoutException -> Problem("timeout", "Die Anmeldung ist abgelaufen. Bitte starte sie erneut.")
        is IOException -> Problem("network", "Die Verbindung zum T3-Server wurde unterbrochen.")
        else -> Problem("oauth_error", "Die Anmeldung konnte nicht abgeschlossen werden.")
    }

    companion object {
        private const val DEFAULT_CLIENT_NAME = "Purple Prompt"
        private const val DEFAULT_TOTAL_TTL_MS = 180_000L
        private const val DEFAULT_CLIENT_READ_TIMEOUT_MS = 5_000

        private const val HTTP_CONNECT_TIMEOUT_MS = 10_000L
        private const val HTTP_READ_TIMEOUT_MS = 15_000L
        private const val HTTP_WRITE_TIMEOUT_MS = 15_000L
        private const val HTTP_STEP_TIMEOUT_MS = 20_000L
        private const val REVOKE_TOTAL_TIMEOUT_MS = 10_000L

        private const val MAX_JSON_RESPONSE_BYTES = 64L * 1024L
        private const val MAX_CALLBACK_HEADER_BYTES = 16 * 1024
        private const val MAX_CALLBACK_REQUEST_LINE_BYTES = 8 * 1024
        private const val MAX_CALLBACK_HEADER_COUNT = 64
        private const val MAX_CALLBACK_QUERY_PARAMS = 32
        private const val MAX_STRAY_REQUESTS = 32

        private const val CALLBACK_PATH_PREFIX = "/callback/"
        private const val CALLBACK_PATH_RANDOM_BYTES = 16
        private const val PKCE_VERIFIER_RANDOM_BYTES = 48
        private const val STATE_RANDOM_BYTES = 32

        private const val MAX_CLIENT_ID_LENGTH = 4096
        private const val MAX_AUTH_CODE_LENGTH = 2048
        private const val MAX_ACCESS_TOKEN_LENGTH = 4096
        private const val MAX_SCOPE_LENGTH = 2048

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val RESOURCE_METADATA_REGEX =
            Regex("""(?:^|[\s,])resource_metadata\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
        private val BEARER_CHALLENGE_REGEX =
            Regex("""(?:^|[\s,])Bearer(?:\s|$)""", RegexOption.IGNORE_CASE)

        private val secureRandom = SecureRandom()

        private val defaultClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(HTTP_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(HTTP_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(HTTP_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(HTTP_STEP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        private const val HTML_STYLES =
            "*{box-sizing:border-box}" +
                "body{margin:0;min-height:100vh;display:grid;place-items:center;padding:32px 16px;" +
                "background:#100e18;color:#f9f6ff;font:16px/1.5 system-ui,-apple-system,sans-serif}" +
                "main{width:min(100%,420px)}" +
                "h1{margin:0 0 12px;font-size:24px;line-height:1.2}" +
                "p{margin:0;color:#c4bbd6}"

        private const val HTML_SUCCESS =
            "<!doctype html><html lang=\"de\"><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                "<title>Purple Prompt · Verbunden</title><style>$HTML_STYLES</style></head>" +
                "<body><main><h1>Verbunden</h1>" +
                "<p>Die Anmeldung bei T3 wurde abgeschlossen. Du kannst dieses Fenster jetzt schließen und zu Purple Prompt zurückkehren.</p>" +
                "</main></body></html>"

        private const val HTML_DENIED =
            "<!doctype html><html lang=\"de\"><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                "<title>Purple Prompt · Abgebrochen</title><style>$HTML_STYLES</style></head>" +
                "<body><main><h1>Anmeldung abgebrochen</h1>" +
                "<p>Der Zugriff wurde in T3 nicht freigegeben. Du kannst dieses Fenster schließen und zu Purple Prompt zurückkehren.</p>" +
                "</main></body></html>"

        private const val HTML_ERROR =
            "<!doctype html><html lang=\"de\"><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                "<title>Purple Prompt · Fehler</title><style>$HTML_STYLES</style></head>" +
                "<body><main><h1>Anmeldung fehlgeschlagen</h1>" +
                "<p>Die Anmeldung konnte nicht abgeschlossen werden. Schließe dieses Fenster und starte den Vorgang in Purple Prompt erneut.</p>" +
                "</main></body></html>"

        /**
         * Validates and canonicalizes a T3 MCP endpoint URL.
         *
         * Only HTTPS URLs or exact loopback (`localhost`, `127.0.0.1`, `[::1]`) HTTP URLs whose
         * canonical path ends with `/mcp` are accepted. Delegates host, scheme, port, IDN, IPv6, and
         * character validation to [ServerUrlValidator].
         *
         * @throws Problem with code `"url"` and a sanitized German message if invalid.
         */
        fun canonical(input: String): String {
            val trimmed = trimOuterAsciiWhitespace(input)
            val canonicalized = try {
                ServerUrlValidator.canonicalize(trimmed)
            } catch (e: IllegalArgumentException) {
                throw Problem("url", e.message ?: "Ungültige T3-MCP-Adresse.")
            }

            val origin = canonicalOrigin(canonicalized)
            val path = canonicalized.substring(origin.length)
            if (!path.endsWith("/mcp")) {
                throw Problem("url", "Die T3-Adresse muss auf /mcp enden.")
            }
            return canonicalized
        }

        /**
         * Best-effort RFC 7009 token revocation against the T3 authorization server's discovered
         * same-origin `revocation_endpoint`. Never throws and never sends credentials cross-origin
         * or over non-loopback cleartext.
         */
        fun revoke(device: DeviceCredentials) {
            revoke(device, defaultClient)
        }

        internal fun revoke(device: DeviceCredentials, httpClient: OkHttpClient) {
            try {
                val canonicalMcpUrl = canonical(device.baseUrl)
                if (!isValidCredentialToken(device.token, MAX_ACCESS_TOKEN_LENGTH)) return

                val origin = canonicalOrigin(canonicalMcpUrl)
                val deadlineNanos = System.nanoTime() +
                    TimeUnit.MILLISECONDS.toNanos(REVOKE_TOTAL_TIMEOUT_MS)

                val probe = T3Login(httpClient = httpClient, totalTtlMs = REVOKE_TOTAL_TIMEOUT_MS)
                val metadata = probe.discover(
                    canonicalMcpUrl = canonicalMcpUrl,
                    origin = origin,
                    requireRegistration = false,
                    deadlineNanos = deadlineNanos,
                )
                val revocationEndpoint = metadata.revocationEndpoint ?: return

                val form = FormBody.Builder(StandardCharsets.UTF_8)
                    .add("token", device.token)
                    .add("token_type_hint", "access_token")
                    .build()

                val request = Request.Builder()
                    .url(revocationEndpoint.toHttpUrl())
                    .post(form)
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-store")
                    .build()

                probe.executeCall(request, origin, deadlineNanos) { response ->
                    // Drain/close response cleanly; RFC 7009 revocation is best-effort.
                    response.code
                }
            } catch (_: Throwable) {
                // Best-effort revocation must never fail local cleanup or leak credentials.
            }
        }

        private fun hardenClient(base: OkHttpClient): OkHttpClient =
            base.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .build()

        private fun bindLoopbackSocket(): ServerSocket {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = false
                val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                socket.bind(InetSocketAddress(loopback, 0), 8)
                return socket
            } catch (t: Throwable) {
                closeQuietly(socket)
                throw Problem("network", "Lokaler Anmelde-Port konnte nicht geöffnet werden.")
            }
        }

        private fun buildAuthorizationUrl(
            authorizationEndpoint: String,
            expectedOrigin: String,
            clientId: String,
            redirectUri: String,
            codeChallenge: String,
            state: String,
            resource: String,
        ): String {
            val built = authorizationEndpoint.toHttpUrl().newBuilder()
                .addQueryParameter("response_type", "code")
                .addQueryParameter("client_id", clientId)
                .addQueryParameter("redirect_uri", redirectUri)
                .addQueryParameter("code_challenge", codeChallenge)
                .addQueryParameter("code_challenge_method", "S256")
                .addQueryParameter("state", state)
                .addQueryParameter("resource", resource)
                .build()

            val expectedUrl = expectedOrigin.toHttpUrl()
            if (
                built.scheme != expectedUrl.scheme ||
                built.host != expectedUrl.host ||
                built.port != expectedUrl.port ||
                built.username.isNotEmpty() ||
                built.password.isNotEmpty() ||
                built.fragment != null
            ) {
                throw Problem("oauth_origin", "Der Anmelde-Link zeigt auf einen anderen Server.")
            }
            return built.toString()
        }

        private fun validateSameOriginEndpoint(rawUrl: String, expectedOrigin: String): String {
            val canonicalEndpoint = try {
                ServerUrlValidator.canonicalize(rawUrl)
            } catch (_: IllegalArgumentException) {
                throw Problem("oauth_origin", "Ungültige Endpunkt-Adresse in den OAuth-Metadaten.")
            }
            if (canonicalOrigin(canonicalEndpoint) != expectedOrigin) {
                throw Problem("oauth_origin", "Der T3-Server verweist auf eine fremde Adresse.")
            }
            return canonicalEndpoint
        }

        private fun verifyRequestOrigin(request: Request, expectedOrigin: String) {
            val url = request.url
            val expected = expectedOrigin.toHttpUrl()
            if (
                url.scheme != expected.scheme ||
                url.host != expected.host ||
                url.port != expected.port ||
                url.username.isNotEmpty() ||
                url.password.isNotEmpty()
            ) {
                throw Problem("oauth_origin", "Anfrage an fremde Server-Adresse wurde blockiert.")
            }
            if (url.scheme == "http" && !isExactLoopbackHost(url.host)) {
                throw Problem("oauth_origin", "Unverschlüsselte Verbindungen sind nur lokal erlaubt.")
            }
        }

        private fun isExactLoopbackHost(host: String): Boolean =
            host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"

        private fun canonicalOrigin(canonicalUrl: String): String {
            val schemeSep = canonicalUrl.indexOf("://")
            if (schemeSep <= 0) {
                throw Problem("url", "Ungültige Server-Adresse.")
            }
            val slashIdx = canonicalUrl.indexOf('/', schemeSep + 3)
            return if (slashIdx >= 0) canonicalUrl.substring(0, slashIdx) else canonicalUrl
        }

        private fun parseJsonBody(
            response: okhttp3.Response,
            errorCode: String,
            errorMessage: String,
        ): JSONObject {
            val contentType = response.header("Content-Type")
            if (mediaType(contentType) != "application/json") {
                throw Problem(errorCode, errorMessage)
            }
            val declaredLength = response.header("Content-Length")?.trim()?.toLongOrNull()
            if (declaredLength != null && declaredLength > MAX_JSON_RESPONSE_BYTES) {
                throw Problem("size", "Die Antwort des T3-Servers ist zu groß.")
            }
            val source = response.body.source()
            if (source.request(MAX_JSON_RESPONSE_BYTES + 1L)) {
                throw Problem("size", "Die Antwort des T3-Servers ist zu groß.")
            }
            val raw = source.readUtf8()
            if (!raw.trimStart().startsWith("{")) {
                throw Problem(errorCode, errorMessage)
            }
            return try {
                JSONObject(raw)
            } catch (_: Exception) {
                throw Problem(errorCode, errorMessage)
            }
        }

        private fun mapTokenError(
            oauthError: String?,
            httpStatus: Int,
            fallbackCode: String,
            fallbackMessage: String,
        ): Problem = when {
            oauthError == "invalid_grant" -> Problem(
                "oauth_token",
                "Der Anmeldecode ist ungültig oder abgelaufen. Bitte starte die Anmeldung erneut.",
            )
            oauthError == "invalid_client" -> Problem(
                "oauth_token",
                "Die App-Registrierung wurde vom T3-Server nicht anerkannt.",
            )
            oauthError == "access_denied" -> Problem(
                "oauth_denied",
                "Die Anmeldung wurde in T3 abgelehnt.",
            )
            httpStatus >= 500 -> Problem(
                "network",
                "Der T3-Server ist vorübergehend nicht erreichbar.",
            )
            else -> Problem(fallbackCode, fallbackMessage)
        }

        private fun extractResourceMetadataUrl(wwwAuthenticate: String): String? {
            if (!BEARER_CHALLENGE_REGEX.containsMatchIn(wwwAuthenticate)) return null
            val match = RESOURCE_METADATA_REGEX.find(wwwAuthenticate) ?: return null
            return match.groupValues.getOrNull(1)?.takeIf(String::isNotBlank)
        }

        private fun readCallbackRequest(input: InputStream): ParsedCallbackRequest? {
            val raw = ByteArrayOutputStream(512)
            var crlfState = 0 // Tracks \r\n\r\n header terminator.
            var lastWasLf = false
            var terminated = false
            while (raw.size() < MAX_CALLBACK_HEADER_BYTES) {
                val b = input.read()
                if (b == -1 || b == 0) return null
                raw.write(b)

                if (b == '\n'.code) {
                    if (lastWasLf || crlfState == 3) {
                        terminated = true
                        break
                    }
                    lastWasLf = true
                    crlfState = if (crlfState == 1) 2 else 0
                } else if (b == '\r'.code) {
                    lastWasLf = false
                    crlfState = if (crlfState == 2) 3 else 1
                } else {
                    lastWasLf = false
                    crlfState = 0
                }
            }
            if (!terminated) return null

            val headerText = raw.toString(StandardCharsets.ISO_8859_1.name())
            val lines = headerText.split('\n')
            if (lines.isEmpty()) return null

            val requestLine = lines[0].removeSuffix("\r")
            if (requestLine.isEmpty() || requestLine.length > MAX_CALLBACK_REQUEST_LINE_BYTES) {
                return null
            }
            for (ch in requestLine) {
                if (ch.code < 0x20 || ch.code == 0x7F) return null
            }

            val parts = requestLine.split(' ')
            if (parts.size != 3) return null
            val method = parts[0]
            val target = parts[1]
            val version = parts[2]
            if (method.isEmpty() || !method.all { it in 'A'..'Z' }) return null
            if (version != "HTTP/1.1" && version != "HTTP/1.0") return null
            if (!target.startsWith("/") || target.indexOf('#') >= 0 || target.indexOf('\\') >= 0) {
                return null
            }

            val queryIdx = target.indexOf('?')
            val rawPath = if (queryIdx >= 0) target.substring(0, queryIdx) else target
            val rawQuery = if (queryIdx >= 0) target.substring(queryIdx + 1) else null

            var hostHeader: String? = null
            var headerCount = 0
            for (i in 1 until lines.size) {
                val line = lines[i].removeSuffix("\r")
                if (line.isEmpty()) break
                if (line.indexOf('\r') >= 0) return null
                headerCount++
                if (headerCount > MAX_CALLBACK_HEADER_COUNT) return null
                val colon = line.indexOf(':')
                if (colon <= 0) return null
                val name = line.substring(0, colon)
                if (name.any { it.code <= 0x20 || it.code >= 0x7F }) return null
                if (name.equals("Host", ignoreCase = true)) {
                    if (hostHeader != null) return null // Reject duplicate Host headers.
                    hostHeader = line.substring(colon + 1).trim()
                }
            }

            return ParsedCallbackRequest(
                method = method,
                rawPath = rawPath,
                rawQuery = rawQuery,
                hostHeader = hostHeader,
                httpVersion = version,
            )
        }

        private fun parseStrictQuery(rawQuery: String?): Map<String, String>? {
            if (rawQuery.isNullOrEmpty()) return null
            val segments = rawQuery.split('&')
            if (segments.size > MAX_CALLBACK_QUERY_PARAMS) return null

            val result = LinkedHashMap<String, String>(segments.size)
            for (segment in segments) {
                if (segment.isEmpty()) return null
                val eq = segment.indexOf('=')
                if (eq <= 0) return null
                val rawKey = segment.substring(0, eq)
                val rawValue = segment.substring(eq + 1)
                val key = decodeFormComponentStrict(rawKey) ?: return null
                val value = decodeFormComponentStrict(rawValue) ?: return null
                if (result.containsKey(key)) return null // Reject HTTP parameter pollution.
                result[key] = value
            }
            return result
        }

        private fun decodeFormComponentStrict(encoded: String): String? {
            val out = ByteArray(encoded.length)
            var count = 0
            var i = 0
            while (i < encoded.length) {
                val c = encoded[i]
                when {
                    c == '%' -> {
                        if (i + 2 >= encoded.length) return null
                        val hi = hexDigit(encoded[i + 1])
                        val lo = hexDigit(encoded[i + 2])
                        if (hi < 0 || lo < 0) return null
                        out[count++] = ((hi shl 4) or lo).toByte()
                        i += 3
                    }
                    c == '+' -> {
                        out[count++] = ' '.code.toByte()
                        i++
                    }
                    c.code in 0x21..0x7E -> {
                        out[count++] = c.code.toByte()
                        i++
                    }
                    else -> return null
                }
            }
            return try {
                StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(out, 0, count))
                    .toString()
            } catch (_: Exception) {
                null
            } finally {
                out.fill(0, 0, count)
            }
        }

        private fun writeHtmlQuietly(socket: Socket, status: Int, reason: String, html: String) {
            writeHttpResponseQuietly(
                socket = socket,
                status = status,
                reason = reason,
                contentType = "text/html; charset=utf-8",
                body = html,
            )
        }

        private fun writePlainQuietly(
            socket: Socket,
            status: Int,
            reason: String,
            body: String,
            extraHeaders: String = "",
        ) {
            writeHttpResponseQuietly(
                socket = socket,
                status = status,
                reason = reason,
                contentType = "text/plain; charset=utf-8",
                body = body,
                extraHeaders = extraHeaders,
            )
        }

        private fun writeHttpResponseQuietly(
            socket: Socket,
            status: Int,
            reason: String,
            contentType: String,
            body: String,
            extraHeaders: String = "",
        ) {
            try {
                val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
                val headers = buildString {
                    append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
                    append("Content-Type: ").append(contentType).append("\r\n")
                    append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                    append("Cache-Control: no-store, no-cache, max-age=0, must-revalidate\r\n")
                    append("Pragma: no-cache\r\n")
                    append("Expires: 0\r\n")
                    append("Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'\r\n")
                    append("X-Frame-Options: DENY\r\n")
                    append("X-Content-Type-Options: nosniff\r\n")
                    append("Referrer-Policy: no-referrer\r\n")
                    if (extraHeaders.isNotEmpty()) append(extraHeaders)
                    append("Connection: close\r\n")
                    append("\r\n")
                }.toByteArray(StandardCharsets.ISO_8859_1)

                val out = socket.getOutputStream()
                out.write(headers)
                out.write(bodyBytes)
                out.flush()
                try {
                    socket.shutdownOutput()
                } catch (_: Throwable) {
                }
            } catch (_: Throwable) {
                // Best-effort browser response; do not fail token completion if tab closed early.
            }
        }

        private fun isValidCredentialToken(value: String, maxLength: Int): Boolean {
            if (value.isEmpty() || value.length > maxLength) return false
            for (c in value) {
                if (c.code !in 0x21..0x7E) return false
            }
            return true
        }

        private fun isValidScopeString(scope: String): Boolean {
            if (scope.length > MAX_SCOPE_LENGTH) return false
            val tokens = scope.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
            if (tokens.isEmpty()) return false
            for (token in tokens) {
                for (c in token) {
                    val code = c.code
                    val allowed = code == 0x21 || code in 0x23..0x5B || code in 0x5D..0x7E
                    if (!allowed) return false
                }
            }
            return true
        }

        private fun randomBase64Url(numBytes: Int): String {
            val bytes = ByteArray(numBytes)
            secureRandom.nextBytes(bytes)
            return try {
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            } finally {
                bytes.fill(0)
            }
        }

        private fun sha256Base64Url(asciiInput: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(asciiInput.toByteArray(StandardCharsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        private fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(
                a.toByteArray(StandardCharsets.UTF_8),
                b.toByteArray(StandardCharsets.UTF_8),
            )

        private fun mediaType(contentType: String?): String =
            contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()

        private fun trimOuterAsciiWhitespace(input: String): String {
            var start = 0
            var end = input.length
            while (start < end && isAsciiTrimWhitespace(input[start])) start++
            while (end > start && isAsciiTrimWhitespace(input[end - 1])) end--
            return if (start == 0 && end == input.length) input else input.substring(start, end)
        }

        private fun isAsciiTrimWhitespace(c: Char): Boolean =
            c == ' ' || c == '\t' || c == '\r' || c == '\n'

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        private fun remainingMillis(deadlineNanos: Long): Long =
            TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())

        private fun cancelledProblem(): Problem =
            Problem("cancelled", "Die Anmeldung wurde abgebrochen.")

        private fun closeQuietly(socket: ServerSocket?) {
            if (socket == null) return
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }

        private fun closeQuietly(socket: Socket?) {
            if (socket == null) return
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }

        private fun JSONObject.str(key: String): String? =
            (opt(key) as? String)?.takeIf(String::isNotBlank)

        private fun JSONArray.stringList(): List<String>? {
            val out = ArrayList<String>(length())
            for (i in 0 until length()) {
                val item = opt(i) as? String ?: return null
                out.add(item)
            }
            return out
        }
    }
}
