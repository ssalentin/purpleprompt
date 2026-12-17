package dev.t3talk.direct

import dev.t3talk.Problem
import dev.t3talk.security.DeviceCredentials
import dev.t3talk.security.ServerUrlValidator
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class T3LoginTest {

    @Test
    fun canonicalAcceptsHttpsAndExactLoopbackMcpUrls() {
        assertEquals(
            "https://t3.example.com/mcp",
            T3Login.canonical("  HTTPS://T3.Example.COM:443/mcp/ \r\n"),
        )
        assertEquals(
            "https://host.t3.codes:8443/mcp",
            T3Login.canonical("https://host.t3.codes:8443/mcp"),
        )
        assertEquals(
            "https://host.example.com/t3/mcp",
            T3Login.canonical("https://host.example.com/t3/mcp/"),
        )
        assertEquals(
            "https://xn--hren-5qa.example.com/mcp",
            T3Login.canonical("https://Hören.Example.com/mcp/"),
        )
        assertEquals(
            "https://[2001:db8::1]/mcp",
            T3Login.canonical("https://[2001:0DB8:0000:0000:0000:0000:0000:0001]:443/mcp"),
        )
        assertEquals(
            "http://127.0.0.1:3773/mcp",
            T3Login.canonical("http://127.0.0.1:3773/mcp"),
        )
        assertEquals(
            "http://localhost:3773/mcp",
            T3Login.canonical("http://LOCALHOST:3773/mcp/"),
        )
        assertEquals(
            "http://[::1]:3773/mcp",
            T3Login.canonical("http://[0:0:0:0:0:0:0:1]:3773/mcp"),
        )
        assertEquals(
            "http://127.0.0.1/mcp",
            T3Login.canonical("http://127.0.0.1:80/mcp"),
        )
    }

    @Test
    fun canonicalRejectsInvalidOrNonMcpOrCleartextUrlsWithoutLeakingInput() {
        val secret = "SUPER_SECRET_TOKEN_987654"
        val invalidInputs = listOf(
            "",
            "   ",
            "http://t3.example.com/mcp",
            "http://sub.localhost:3773/mcp",
            "http://127.0.0.2:3773/mcp",
            "http://0.0.0.0:3773/mcp",
            "https://t3.example.com",
            "https://t3.example.com/",
            "https://t3.example.com/v1",
            "https://t3.example.com/notmcp",
            "https://t3.example.com/mcp/extra",
            "https://t3.example.com/MCP",
            "https://t3.example.com/mcp?secret=$secret",
            "https://t3.example.com/mcp#$secret",
            "https://user:$secret@t3.example.com/mcp",
            "https://t3.example.com/mcp//",
            "ftp://t3.example.com/mcp",
            "https://t3.example.com/mcp\u0000$secret",
        )

        for (raw in invalidInputs) {
            try {
                T3Login.canonical(raw)
                fail("Expected Problem for invalid URL: $raw")
            } catch (p: Problem) {
                assertEquals("url", p.code)
                assertFalse("Leaked secret in message", p.message.orEmpty().contains(secret))
                assertFalse("Leaked raw host in message", p.message.orEmpty().contains("t3.example.com"))
            }
        }
    }

    @Test
    fun fullFlowSupportsFullAccessViaT3UiAndIgnoresStrayLoopbackProbes() {
        FakeT3OAuthServer().use { server ->
            server.grantedScope =
                "orchestration:read orchestration:operate settings:write source-control:write"

            val login = T3Login(totalTtlMs = 10_000L)
            val authUrl = login.begin(server.mcpUrl)
            val parsedAuth = authUrl.toHttpUrl()

            assertEquals("http", parsedAuth.scheme)
            assertEquals("127.0.0.1", parsedAuth.host)
            assertEquals(server.port, parsedAuth.port)
            assertEquals("/oauth/mcp/authorize", parsedAuth.encodedPath)
            assertEquals("code", parsedAuth.queryParameter("response_type"))
            assertEquals(server.registeredClientId.get(), parsedAuth.queryParameter("client_id"))
            assertEquals("S256", parsedAuth.queryParameter("code_challenge_method"))
            assertEquals(server.mcpUrl, parsedAuth.queryParameter("resource"))
            // Must NOT cap user-selected rights via scope query parameter.
            assertNull(parsedAuth.queryParameter("scope"))

            val codeChallenge = parsedAuth.queryParameter("code_challenge")
            assertNotNull(codeChallenge)
            assertTrue(Regex("^[A-Za-z0-9_-]{43}$").matches(codeChallenge!!))

            val state = parsedAuth.queryParameter("state")
            assertNotNull(state)
            assertTrue(state!!.length >= 32)

            val redirectUri = parsedAuth.queryParameter("redirect_uri")
            assertNotNull(redirectUri)
            val parsedRedirect = redirectUri!!.toHttpUrl()
            assertEquals("http", parsedRedirect.scheme)
            assertEquals("127.0.0.1", parsedRedirect.host)
            assertTrue(parsedRedirect.port in 1025..65535)
            assertTrue(parsedRedirect.encodedPath.startsWith("/callback/"))

            // Verify registration payload did NOT set peer-link software_id and used public client auth.
            val reg = server.lastRegisterPayload.get()
            assertNotNull(reg)
            assertEquals("none", reg!!.getString("token_endpoint_auth_method"))
            assertFalse(reg.has("software_id"))
            assertEquals(redirectUri, reg.getJSONArray("redirect_uris").getString(0))

            // Start finish() on a background worker thread, just like Android worker execution.
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<DeviceCredentials> { login.finish() }

                val probeClient = OkHttpClient.Builder()
                    .followRedirects(false)
                    .build()

                // 1. Browser /favicon.ico probe gets 404 with security headers and must NOT abort login.
                probeClient.newCall(
                    Request.Builder().url("http://127.0.0.1:${parsedRedirect.port}/favicon.ico").get().build(),
                ).execute().use { resp ->
                    assertEquals(404, resp.code)
                    assertSecurityHeaders(resp)
                }

                // 2. Wrong path gets 404 and must NOT abort login.
                probeClient.newCall(
                    Request.Builder().url("http://127.0.0.1:${parsedRedirect.port}/callback/wrong?code=x&state=$state").get().build(),
                ).execute().use { resp ->
                    assertEquals(404, resp.code)
                    assertSecurityHeaders(resp)
                }

                // 3. DNS rebinding probe (wrong Host header) gets 400 and must NOT abort login.
                val rebindResp = sendRawHttp(
                    parsedRedirect.port,
                    "GET ${parsedRedirect.encodedPath}?code=bad&state=$state&iss=${server.origin} HTTP/1.1\r\n" +
                        "Host: evil.example.com:${parsedRedirect.port}\r\n\r\n",
                )
                assertTrue(rebindResp.startsWith("HTTP/1.1 400 "))

                // 4. Non-GET to expected callback path gets 405 and must NOT abort login.
                probeClient.newCall(
                    Request.Builder().url(redirectUri).post("".toRequestBody(null)).build(),
                ).execute().use { resp ->
                    assertEquals(405, resp.code)
                    assertEquals("GET", resp.header("Allow"))
                    assertSecurityHeaders(resp)
                }

                // 5. Real browser approval callback with code, state, and iss.
                val approvedCode = server.issueCode(
                    clientId = parsedAuth.queryParameter("client_id")!!,
                    redirectUri = redirectUri,
                    codeChallenge = codeChallenge,
                    resource = server.mcpUrl,
                )
                val callbackUrl = parsedRedirect.newBuilder()
                    .addQueryParameter("code", approvedCode)
                    .addQueryParameter("state", state)
                    .addQueryParameter("iss", server.origin)
                    .build()

                probeClient.newCall(Request.Builder().url(callbackUrl).get().build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertSecurityHeaders(resp)
                    assertTrue(resp.header("Content-Type").orEmpty().startsWith("text/html"))
                    val html = resp.body.string()
                    assertFalse("Completion HTML must contain no script", html.contains("<script", ignoreCase = true))
                    assertFalse("Must not leak code in HTML", html.contains(approvedCode))
                    assertFalse("Must not leak state in HTML", html.contains(state))
                    assertFalse("Must not leak token in HTML", html.contains(server.issuedToken))
                    assertTrue(html.contains("Verbunden"))
                }

                val creds = future.get(5, TimeUnit.SECONDS)
                assertEquals(server.mcpUrl, creds.baseUrl)
                assertEquals(server.issuedToken, creds.token)
                assertTrue(creds.direct)
                assertEquals(creds.baseUrl, ServerUrlValidator.canonicalize(creds.baseUrl))

                // Verify token endpoint received exact RFC 6749/7636/8707 parameters.
                val tokenParams = server.lastTokenParams.get()
                assertNotNull(tokenParams)
                assertEquals("authorization_code", tokenParams!!["grant_type"])
                assertEquals(approvedCode, tokenParams["code"])
                assertEquals(redirectUri, tokenParams["redirect_uri"])
                assertEquals(server.registeredClientId.get(), tokenParams["client_id"])
                assertEquals(server.mcpUrl, tokenParams["resource"])
                assertEquals(codeChallenge, sha256Base64Url(tokenParams["code_verifier"]!!))

                // Loopback listener must be closed after completion.
                assertPortClosed(parsedRedirect.port)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun discoveryFallsBackToRootProtectedResourceAndWwwAuthenticate() {
        // Case 1: /.well-known/oauth-protected-resource/mcp returns 404 -> root PRM succeeds with read-only.
        FakeT3OAuthServer().use { server ->
            server.servePathSpecificPrm = false
            server.grantedScope = "orchestration:read"

            val creds = completeLogin(server)
            assertEquals(server.mcpUrl, creds.baseUrl)
            assertEquals(server.issuedToken, creds.token)
        }

        // Case 2: Both well-known PRM endpoints return 404 -> /mcp 401 WWW-Authenticate resource_metadata succeeds.
        FakeT3OAuthServer().use { server ->
            server.servePathSpecificPrm = false
            server.serveRootPrm = false
            server.customPrmPath = "/meta/t3-prm"
            server.grantedScope = "orchestration:read orchestration:operate"

            val creds = completeLogin(server)
            assertEquals(server.mcpUrl, creds.baseUrl)
            assertEquals(server.issuedToken, creds.token)
        }
    }

    @Test
    fun stateMismatchFailsImmediatelyWithoutTokenExchange() {
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 10_000L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val redirectUri = parsedAuth.queryParameter("redirect_uri")!!
            val parsedRedirect = redirectUri.toHttpUrl()
            val state = parsedAuth.queryParameter("state")!!
            val code = server.issueCode(
                parsedAuth.queryParameter("client_id")!!,
                redirectUri,
                parsedAuth.queryParameter("code_challenge")!!,
                server.mcpUrl,
            )

            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Throwable?> {
                    try {
                        login.finish()
                        null
                    } catch (t: Throwable) {
                        t
                    }
                }

                val badCallback = parsedRedirect.newBuilder()
                    .addQueryParameter("code", code)
                    .addQueryParameter("state", "wrong-state-value")
                    .addQueryParameter("iss", server.origin)
                    .build()
                OkHttpClient().newCall(Request.Builder().url(badCallback).get().build()).execute().use { resp ->
                    assertEquals(400, resp.code)
                    assertSecurityHeaders(resp)
                    val body = resp.body.string()
                    assertFalse(body.contains("<script", ignoreCase = true))
                    assertFalse(body.contains(state))
                    assertFalse(body.contains(code))
                }

                val thrown = future.get(5, TimeUnit.SECONDS)
                assertTrue(thrown is Problem)
                assertEquals("oauth_state", (thrown as Problem).code)
                assertFalse(thrown.message.orEmpty().contains(state))
                assertEquals(0, server.tokenRequests.get())
                assertPortClosed(parsedRedirect.port)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun missingStateAndDuplicateStateAreRejected() {
        // Missing state
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 10_000L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val parsedRedirect = parsedAuth.queryParameter("redirect_uri")!!.toHttpUrl()

            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Throwable?> {
                    runCatching { login.finish() }.exceptionOrNull()
                }
                val callback = parsedRedirect.newBuilder()
                    .addQueryParameter("code", "some-code")
                    .addQueryParameter("iss", server.origin)
                    .build()
                OkHttpClient().newCall(Request.Builder().url(callback).get().build()).execute().use { resp ->
                    assertEquals(400, resp.code)
                }
                val thrown = future.get(5, TimeUnit.SECONDS) as Problem
                assertEquals("oauth_state", thrown.code)
                assertEquals(0, server.tokenRequests.get())
            } finally {
                executor.shutdownNow()
            }
        }

        // Duplicate state parameter (HTTP parameter pollution)
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 10_000L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val redirectUri = parsedAuth.queryParameter("redirect_uri")!!
            val state = parsedAuth.queryParameter("state")!!

            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Throwable?> {
                    runCatching { login.finish() }.exceptionOrNull()
                }
                val pollutedUrl = "$redirectUri?code=abc&state=evil&state=$state&iss=${server.origin}"
                OkHttpClient().newCall(Request.Builder().url(pollutedUrl).get().build()).execute().use { resp ->
                    assertEquals(400, resp.code)
                }
                val thrown = future.get(5, TimeUnit.SECONDS) as Problem
                assertEquals("oauth_callback", thrown.code)
                assertEquals(0, server.tokenRequests.get())
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun wrongOrMissingIssuerIsRejected() {
        // Wrong iss
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 10_000L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val parsedRedirect = parsedAuth.queryParameter("redirect_uri")!!.toHttpUrl()
            val state = parsedAuth.queryParameter("state")!!

            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Throwable?> {
                    runCatching { login.finish() }.exceptionOrNull()
                }
                val callback = parsedRedirect.newBuilder()
                    .addQueryParameter("code", "code123")
                    .addQueryParameter("state", state)
                    .addQueryParameter("iss", "https://attacker.example.com")
                    .build()
                OkHttpClient().newCall(Request.Builder().url(callback).get().build()).execute().use { resp ->
                    assertEquals(400, resp.code)
                    assertSecurityHeaders(resp)
                }
                val thrown = future.get(5, TimeUnit.SECONDS) as Problem
                assertEquals("oauth_issuer", thrown.code)
                assertEquals(0, server.tokenRequests.get())
            } finally {
                executor.shutdownNow()
            }
        }

        // Missing iss when AS advertises authorization_response_iss_parameter_supported=true
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 10_000L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val parsedRedirect = parsedAuth.queryParameter("redirect_uri")!!.toHttpUrl()
            val state = parsedAuth.queryParameter("state")!!

            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Throwable?> {
                    runCatching { login.finish() }.exceptionOrNull()
                }
                val callback = parsedRedirect.newBuilder()
                    .addQueryParameter("code", "code123")
                    .addQueryParameter("state", state)
                    .build()
                OkHttpClient().newCall(Request.Builder().url(callback).get().build()).execute().use { resp ->
                    assertEquals(400, resp.code)
                }
                val thrown = future.get(5, TimeUnit.SECONDS) as Problem
                assertEquals("oauth_issuer", thrown.code)
                assertEquals(0, server.tokenRequests.get())
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun accessDeniedCallbackReturnsSanitizedFailureWithoutLeakingDescription() {
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 10_000L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val parsedRedirect = parsedAuth.queryParameter("redirect_uri")!!.toHttpUrl()
            val state = parsedAuth.queryParameter("state")!!
            val secretDiag = "UNTRUSTED_RAW_ERROR_DETAIL_42"

            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Throwable?> {
                    runCatching { login.finish() }.exceptionOrNull()
                }
                val callback = parsedRedirect.newBuilder()
                    .addQueryParameter("error", "access_denied")
                    .addQueryParameter("error_description", secretDiag)
                    .addQueryParameter("state", state)
                    .addQueryParameter("iss", server.origin)
                    .build()
                OkHttpClient().newCall(Request.Builder().url(callback).get().build()).execute().use { resp ->
                    assertEquals(400, resp.code)
                    assertSecurityHeaders(resp)
                    val html = resp.body.string()
                    assertFalse(html.contains(secretDiag))
                    assertFalse(html.contains("<script", ignoreCase = true))
                    assertTrue(html.contains("Anmeldung abgebrochen"))
                }
                val thrown = future.get(5, TimeUnit.SECONDS) as Problem
                assertEquals("oauth_denied", thrown.code)
                assertFalse(thrown.message.orEmpty().contains(secretDiag))
                assertEquals(0, server.tokenRequests.get())
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun cancelStopsCallbackWaitPromptlyAndClosesListenerSocket() {
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 30_000L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val port = parsedAuth.queryParameter("redirect_uri")!!.toHttpUrl().port

            val executor = Executors.newFixedThreadPool(2)
            try {
                val started = CountDownLatch(1)
                val future = executor.submit<Throwable?> {
                    started.countDown()
                    runCatching { login.finish() }.exceptionOrNull()
                }
                assertTrue(started.await(2, TimeUnit.SECONDS))
                Thread.sleep(60)

                val cancelAt = System.nanoTime()
                // Multiple concurrent cancels must be safe and idempotent.
                val c1 = executor.submit { login.cancel() }
                login.cancel()
                c1.get(2, TimeUnit.SECONDS)

                val thrown = future.get(3, TimeUnit.SECONDS) as Problem
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelAt)
                assertEquals("cancelled", thrown.code)
                assertTrue("Cancellation took too long: ${elapsedMs}ms", elapsedMs < 2_000L)
                assertPortClosed(port)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun cancelStopsInFlightNetworkCallsDuringBeginAndTokenExchange() {
        // 1. Cancel before begin()
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 10_000L)
            login.cancel()
            val err = runCatching { login.begin(server.mcpUrl) }.exceptionOrNull() as Problem
            assertEquals("cancelled", err.code)
        }

        // 2. Cancel during begin() discovery request
        FakeT3OAuthServer().use { server ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            server.beforePrm = {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            val login = T3Login(totalTtlMs = 30_000L)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Throwable?> {
                    runCatching { login.begin(server.mcpUrl) }.exceptionOrNull()
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                val t0 = System.nanoTime()
                login.cancel()
                val err = future.get(3, TimeUnit.SECONDS) as Problem
                assertEquals("cancelled", err.code)
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 2_000L)
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }

        // 3. Cancel during finish() token exchange HTTP request
        FakeT3OAuthServer().use { server ->
            val tokenEntered = CountDownLatch(1)
            val releaseToken = CountDownLatch(1)
            server.beforeToken = {
                tokenEntered.countDown()
                releaseToken.await(10, TimeUnit.SECONDS)
            }
            val login = T3Login(totalTtlMs = 30_000L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val redirectUri = parsedAuth.queryParameter("redirect_uri")!!
            val parsedRedirect = redirectUri.toHttpUrl()
            val code = server.issueCode(
                parsedAuth.queryParameter("client_id")!!,
                redirectUri,
                parsedAuth.queryParameter("code_challenge")!!,
                server.mcpUrl,
            )
            val callbackUrl = parsedRedirect.newBuilder()
                .addQueryParameter("code", code)
                .addQueryParameter("state", parsedAuth.queryParameter("state")!!)
                .addQueryParameter("iss", server.origin)
                .build()

            val executor = Executors.newFixedThreadPool(2)
            try {
                val finishFuture = executor.submit<Throwable?> {
                    runCatching { login.finish() }.exceptionOrNull()
                }
                // Fire callback asynchronously so it doesn't block our test thread while token stalls.
                executor.submit {
                    runCatching {
                        OkHttpClient().newCall(Request.Builder().url(callbackUrl).get().build()).execute().close()
                    }
                }
                assertTrue(tokenEntered.await(3, TimeUnit.SECONDS))
                val t0 = System.nanoTime()
                login.cancel()
                val err = finishFuture.get(3, TimeUnit.SECONDS) as Problem
                assertEquals("cancelled", err.code)
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 2_000L)
                assertPortClosed(parsedRedirect.port)
            } finally {
                releaseToken.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun shortTtlExpiresAndClosesListener() {
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 300L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val port = parsedAuth.queryParameter("redirect_uri")!!.toHttpUrl().port

            val err = runCatching { login.finish() }.exceptionOrNull() as? Problem
            assertNotNull(err)
            assertEquals("timeout", err!!.code)
            assertPortClosed(port)
        }
    }

    @Test
    fun crossOriginMetadataAndRedirectsAreBlocked() {
        FakeT3OAuthServer().use { victim ->
            FakeT3OAuthServer().use { other ->
                assertNotEquals(victim.origin, other.origin)

                // 1. Cross-origin authorization_servers in PRM
                victim.overrideAuthServer = other.origin
                val err1 = runCatching { T3Login().begin(victim.mcpUrl) }.exceptionOrNull() as Problem
                assertEquals("oauth_origin", err1.code)
                assertEquals(0, other.totalHits.get())
                victim.overrideAuthServer = null

                // 2. Cross-origin token_endpoint in AS metadata
                victim.overrideTokenEndpoint = "${other.origin}/oauth/mcp/token"
                val err2 = runCatching { T3Login().begin(victim.mcpUrl) }.exceptionOrNull() as Problem
                assertEquals("oauth_origin", err2.code)
                assertEquals(0, other.totalHits.get())
                victim.overrideTokenEndpoint = null

                // 3. Cross-origin registration_endpoint in AS metadata
                victim.overrideRegisterEndpoint = "${other.origin}/oauth/mcp/register"
                val err3 = runCatching { T3Login().begin(victim.mcpUrl) }.exceptionOrNull() as Problem
                assertEquals("oauth_origin", err3.code)
                assertEquals(0, other.totalHits.get())
                victim.overrideRegisterEndpoint = null

                // 4. Redirect on discovery is never followed
                victim.redirectPrmTo = "${other.origin}/.well-known/oauth-protected-resource/mcp"
                val err4 = runCatching { T3Login().begin(victim.mcpUrl) }.exceptionOrNull() as Problem
                assertEquals("redirect", err4.code)
                assertEquals(0, other.totalHits.get())
                victim.redirectPrmTo = null

                // 5. Missing PKCE S256 support in AS metadata
                victim.challengeMethods = listOf("plain")
                val err5 = runCatching { T3Login().begin(victim.mcpUrl) }.exceptionOrNull() as Problem
                assertEquals("oauth_discovery", err5.code)
                victim.challengeMethods = listOf("S256")

                // 6. Mismatched resource in PRM
                victim.overrideResource = "https://other.example.com/mcp"
                val err6 = runCatching { T3Login().begin(victim.mcpUrl) }.exceptionOrNull() as Problem
                assertEquals("oauth_discovery", err6.code)
                victim.overrideResource = null
            }
        }
    }

    @Test
    fun tokenEndpointErrorIsSanitizedAndReturnsErrorHtmlToBrowser() {
        FakeT3OAuthServer().use { server ->
            val rawSecret = "LEAK_ME_IF_UNSANITIZED_999"
            server.tokenErrorOverride = "invalid_grant" to rawSecret

            val login = T3Login(totalTtlMs = 10_000L)
            val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
            val redirectUri = parsedAuth.queryParameter("redirect_uri")!!
            val parsedRedirect = redirectUri.toHttpUrl()
            val code = server.issueCode(
                parsedAuth.queryParameter("client_id")!!,
                redirectUri,
                parsedAuth.queryParameter("code_challenge")!!,
                server.mcpUrl,
            )

            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Throwable?> {
                    runCatching { login.finish() }.exceptionOrNull()
                }
                val callback = parsedRedirect.newBuilder()
                    .addQueryParameter("code", code)
                    .addQueryParameter("state", parsedAuth.queryParameter("state")!!)
                    .addQueryParameter("iss", server.origin)
                    .build()
                OkHttpClient().newCall(Request.Builder().url(callback).get().build()).execute().use { resp ->
                    assertEquals(502, resp.code)
                    assertSecurityHeaders(resp)
                    val html = resp.body.string()
                    assertFalse(html.contains(rawSecret))
                    assertFalse(html.contains("<script", ignoreCase = true))
                }
                val err = future.get(5, TimeUnit.SECONDS) as Problem
                assertEquals("oauth_token", err.code)
                assertFalse(err.message.orEmpty().contains(rawSecret))
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun revokePostsStandardFormAndNeverSendsCrossOriginOrThrows() {
        FakeT3OAuthServer().use { server ->
            FakeT3OAuthServer().use { other ->
                val creds = DeviceCredentials(server.mcpUrl, "t3_secret_access_token_xyz")

                // 1. Standard RFC 7009 revocation
                T3Login.revoke(creds)
                val form = server.lastRevokeParams.get()
                assertNotNull(form)
                assertEquals(creds.token, form!!["token"])
                assertEquals("access_token", form["token_type_hint"])

                // 2. Cross-origin revocation_endpoint must NEVER receive token and must NOT throw
                server.overrideRevokeEndpoint = "${other.origin}/oauth/mcp/revoke"
                T3Login.revoke(creds)
                assertNull(other.lastRevokeParams.get())
                assertEquals(0, other.totalHits.get())
            }
        }

        // 3. Unreachable server or invalid credentials must not throw (best-effort)
        T3Login.revoke(DeviceCredentials("http://127.0.0.1:1/mcp", "tok_unreachable", direct = true))
        T3Login.revoke(DeviceCredentials("http://evil.example.com/mcp", "tok_cleartext", direct = true))
    }

    @Test
    fun registrationFailureClosesBoundLoopbackSocketAndLifecycleGuardsEnforceOrder() {
        // finish() before begin() fails cleanly with state error.
        val unstarted = T3Login()
        val unstartedErr = runCatching { unstarted.finish() }.exceptionOrNull() as Problem
        assertEquals("state", unstartedErr.code)

        // Registration failure after binding listener socket must close the socket immediately.
        FakeT3OAuthServer().use { server ->
            server.failRegisterStatus = 400
            val login = T3Login(totalTtlMs = 5_000L)
            val regErr = runCatching { login.begin(server.mcpUrl) }.exceptionOrNull() as Problem
            assertEquals("oauth_register", regErr.code)
            val registeredRedirect = server.lastRegisterPayload.get()?.getJSONArray("redirect_uris")?.getString(0)
            assertNotNull(registeredRedirect)
            assertPortClosed(registeredRedirect!!.toHttpUrl().port)
        }

        // Calling begin() twice on the same instance fails cleanly.
        FakeT3OAuthServer().use { server ->
            val login = T3Login(totalTtlMs = 5_000L)
            val port = login.begin(server.mcpUrl).toHttpUrl().queryParameter("redirect_uri")!!.toHttpUrl().port
            try {
                val secondErr = runCatching { login.begin(server.mcpUrl) }.exceptionOrNull() as Problem
                assertEquals("state", secondErr.code)
            } finally {
                login.cancel()
            }
            assertPortClosed(port)
        }
    }

    @Test
    fun invalidTokenPayloadAndOversizedMetadataAreRejected() {
        // 1. Oversized metadata (> 64 KiB) fails with "size"
        FakeT3OAuthServer().use { server ->
            server.oversizePrm = true
            val err = runCatching { T3Login().begin(server.mcpUrl) }.exceptionOrNull() as Problem
            assertEquals("size", err.code)
        }

        // 2. Non-Bearer token_type or blank scope rejected
        FakeT3OAuthServer().use { server ->
            server.tokenTypeOverride = "MAC"
            val err = runCatching { completeLogin(server, expectedCallbackStatus = 502) }.exceptionOrNull() as Problem
            assertEquals("oauth_token", err.code)
        }

        FakeT3OAuthServer().use { server ->
            server.grantedScope = "   "
            val err = runCatching { completeLogin(server, expectedCallbackStatus = 502) }.exceptionOrNull() as Problem
            assertEquals("oauth_token", err.code)
        }
    }

    private fun completeLogin(
        server: FakeT3OAuthServer,
        expectedCallbackStatus: Int = 200,
    ): DeviceCredentials {
        val login = T3Login(totalTtlMs = 10_000L)
        val parsedAuth = login.begin(server.mcpUrl).toHttpUrl()
        val redirectUri = parsedAuth.queryParameter("redirect_uri")!!
        val parsedRedirect = redirectUri.toHttpUrl()
        val code = server.issueCode(
            parsedAuth.queryParameter("client_id")!!,
            redirectUri,
            parsedAuth.queryParameter("code_challenge")!!,
            server.mcpUrl,
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<DeviceCredentials> { login.finish() }
            val callback = parsedRedirect.newBuilder()
                .addQueryParameter("code", code)
                .addQueryParameter("state", parsedAuth.queryParameter("state")!!)
                .addQueryParameter("iss", server.origin)
                .build()
            OkHttpClient().newCall(Request.Builder().url(callback).get().build()).execute().use { resp ->
                assertEquals(expectedCallbackStatus, resp.code)
                assertSecurityHeaders(resp)
            }
            return try {
                future.get(5, TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun assertSecurityHeaders(resp: okhttp3.Response) {
        val cache = resp.header("Cache-Control").orEmpty().lowercase()
        assertTrue("Missing no-store in Cache-Control", cache.contains("no-store"))
        assertTrue("Missing no-cache in Cache-Control", cache.contains("no-cache"))
        assertEquals("no-cache", resp.header("Pragma"))
        val csp = resp.header("Content-Security-Policy").orEmpty()
        assertTrue("Missing default-src 'none' in CSP", csp.contains("default-src 'none'"))
        assertTrue("Missing frame-ancestors 'none' in CSP", csp.contains("frame-ancestors 'none'"))
        assertEquals("DENY", resp.header("X-Frame-Options"))
        assertEquals("nosniff", resp.header("X-Content-Type-Options"))
        assertEquals("no-referrer", resp.header("Referrer-Policy"))
    }

    private fun sendRawHttp(port: Int, rawRequest: String): String {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 3_000
            s.getOutputStream().write(rawRequest.toByteArray(StandardCharsets.ISO_8859_1))
            s.getOutputStream().flush()
            return s.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
        }
    }

    private fun assertPortClosed(port: Int) {
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 500)
            }
            fail("Expected loopback port $port to be closed")
        } catch (_: IOException) {
            // Expected: connection refused.
        }
    }

    private fun sha256Base64Url(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /**
     * Offline loopback fake T3 v0.1.15 MCP OAuth server mirroring T3's exact metadata, dynamic
     * registration, PKCE S256 verification, explicit resource binding, and RFC 7009 revocation.
     */
    private class FakeT3OAuthServer : Closeable {
        private val pool = Executors.newCachedThreadPool()
        private val running = AtomicBoolean(true)
        private val activeSockets = CopyOnWriteArrayList<Socket>()
        private val serverSocket: ServerSocket = ServerSocket().apply {
            bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 16)
        }

        val port: Int get() = serverSocket.localPort
        val origin: String get() = "http://127.0.0.1:$port"
        val mcpUrl: String get() = "$origin/mcp"

        @Volatile var servePathSpecificPrm: Boolean = true
        @Volatile var serveRootPrm: Boolean = true
        @Volatile var customPrmPath: String? = null
        @Volatile var overrideResource: String? = null
        @Volatile var overrideAuthServer: String? = null
        @Volatile var overrideTokenEndpoint: String? = null
        @Volatile var overrideRegisterEndpoint: String? = null
        @Volatile var overrideRevokeEndpoint: String? = null
        @Volatile var redirectPrmTo: String? = null
        @Volatile var challengeMethods: List<String> = listOf("S256")
        @Volatile var grantedScope: String = "orchestration:read orchestration:operate"
        @Volatile var issuedToken: String = "t3_mcp_token_valid_1234567890"
        @Volatile var tokenTypeOverride: String = "Bearer"
        @Volatile var failRegisterStatus: Int? = null
        @Volatile var oversizePrm: Boolean = false
        @Volatile var tokenErrorOverride: Pair<String, String>? = null
        @Volatile var beforePrm: (() -> Unit)? = null
        @Volatile var beforeToken: (() -> Unit)? = null

        val totalHits = AtomicInteger(0)
        val tokenRequests = AtomicInteger(0)
        val registeredClientId = AtomicReference<String>()
        val lastRegisterPayload = AtomicReference<JSONObject>()
        val lastTokenParams = AtomicReference<Map<String, String>>()
        val lastRevokeParams = AtomicReference<Map<String, String>>()

        private data class IssuedCode(
            val clientId: String,
            val redirectUri: String,
            val codeChallenge: String,
            val resource: String,
        )

        private data class HttpRequest(
            val method: String,
            val path: String,
            val headers: Map<String, String>,
            val body: String,
        )

        private val codes = java.util.concurrent.ConcurrentHashMap<String, IssuedCode>()
        private val codeSeq = AtomicInteger(0)

        init {
            pool.execute { acceptLoop() }
        }

        fun issueCode(
            clientId: String,
            redirectUri: String,
            codeChallenge: String,
            resource: String,
        ): String {
            val code = "t3_auth_code_${codeSeq.incrementAndGet()}"
            codes[code] = IssuedCode(clientId, redirectUri, codeChallenge, resource)
            return code
        }

        private fun acceptLoop() {
            while (running.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                activeSockets.add(socket)
                pool.execute {
                    try {
                        socket.soTimeout = 10_000
                        val req = readHttpRequest(socket.getInputStream()) ?: return@execute
                        handle(req, socket)
                    } catch (_: Throwable) {
                        runCatching { sendEmpty(socket, 500) }
                    } finally {
                        activeSockets.remove(socket)
                        runCatching { socket.close() }
                    }
                }
            }
        }

        private fun readHttpRequest(input: InputStream): HttpRequest? {
            val raw = ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b == -1) return null
                raw.write(b)
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (state == 4) break
            }
            val headerLines = raw.toString(StandardCharsets.ISO_8859_1.name()).split("\r\n")
            if (headerLines.isEmpty()) return null
            val requestParts = headerLines[0].split(' ')
            if (requestParts.size < 2) return null
            val method = requestParts[0]
            val target = requestParts[1]
            val path = target.substringBefore('?')
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until headerLines.size) {
                val line = headerLines[i]
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] =
                        line.substring(colon + 1).trim()
                }
            }
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyBytes = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val n = input.read(bodyBytes, offset, contentLength - offset)
                if (n == -1) break
                offset += n
            }
            return HttpRequest(method, path, headers, String(bodyBytes, 0, offset, StandardCharsets.UTF_8))
        }

        private fun handle(req: HttpRequest, socket: Socket) {
            totalHits.incrementAndGet()
            val path = req.path
            when {
                path == "/.well-known/oauth-protected-resource/mcp" -> {
                    beforePrm?.invoke()
                    val redir = redirectPrmTo
                    if (redir != null) {
                        sendEmpty(socket, 302, mapOf("Location" to redir))
                        return
                    }
                    if (!servePathSpecificPrm) {
                        sendEmpty(socket, 404)
                        return
                    }
                    if (oversizePrm) {
                        sendJson(socket, 200, prmJson().put("pad", "x".repeat(70_000)))
                        return
                    }
                    sendJson(socket, 200, prmJson())
                }
                path == "/.well-known/oauth-protected-resource" -> {
                    if (!serveRootPrm) {
                        sendEmpty(socket, 404)
                        return
                    }
                    sendJson(socket, 200, prmJson())
                }
                customPrmPath != null && path == customPrmPath -> {
                    sendJson(socket, 200, prmJson())
                }
                path == "/mcp" -> {
                    val prmPath = customPrmPath ?: "/.well-known/oauth-protected-resource/mcp"
                    sendJson(
                        socket,
                        401,
                        JSONObject()
                            .put("error", "invalid_mcp_credential")
                            .put("message", "A valid T3 Code MCP credential is required."),
                        extraHeaders = mapOf(
                            "WWW-Authenticate" to "Bearer resource_metadata=\"$origin$prmPath\"",
                        ),
                    )
                }
                path == "/.well-known/oauth-authorization-server" -> {
                    val meta = JSONObject()
                        .put("issuer", origin)
                        .put("authorization_endpoint", "$origin/oauth/mcp/authorize")
                        .put("token_endpoint", overrideTokenEndpoint ?: "$origin/oauth/mcp/token")
                        .put("registration_endpoint", overrideRegisterEndpoint ?: "$origin/oauth/mcp/register")
                        .put("revocation_endpoint", overrideRevokeEndpoint ?: "$origin/oauth/mcp/revoke")
                        .put("response_types_supported", JSONArray().put("code"))
                        .put("grant_types_supported", JSONArray().put("authorization_code"))
                        .put("code_challenge_methods_supported", JSONArray(challengeMethods))
                        .put("token_endpoint_auth_methods_supported", JSONArray().put("none"))
                        .put("scopes_supported", JSONArray().put("orchestration:read").put("orchestration:operate"))
                        .put("authorization_response_iss_parameter_supported", true)
                    sendJson(socket, 200, meta)
                }
                path == "/oauth/mcp/register" && req.method == "POST" -> {
                    val payload = JSONObject(req.body)
                    lastRegisterPayload.set(payload)
                    val forcedStatus = failRegisterStatus
                    if (forcedStatus != null) {
                        sendJson(
                            socket,
                            forcedStatus,
                            JSONObject()
                                .put("error", "invalid_client_metadata")
                                .put("error_description", "Rejected by test"),
                        )
                        return
                    }
                    val redirects = payload.getJSONArray("redirect_uris")
                    val clientId =
                        "t3cid.${Base64.getUrlEncoder().withoutPadding().encodeToString(req.body.toByteArray())}.sig"
                    registeredClientId.set(clientId)
                    val resp = JSONObject()
                        .put("client_id", clientId)
                        .put("client_name", payload.optString("client_name", "MCP client"))
                        .put("redirect_uris", redirects)
                        .put("grant_types", JSONArray().put("authorization_code"))
                        .put("response_types", JSONArray().put("code"))
                        .put("token_endpoint_auth_method", "none")
                    sendJson(socket, 201, resp)
                }
                path == "/oauth/mcp/token" && req.method == "POST" -> {
                    tokenRequests.incrementAndGet()
                    beforeToken?.invoke()
                    val contentType = req.headers["content-type"].orEmpty()
                    if (!contentType.startsWith("application/x-www-form-urlencoded")) {
                        sendJson(socket, 400, JSONObject().put("error", "invalid_request"))
                        return
                    }
                    val params = parseForm(req.body)
                    lastTokenParams.set(params)
                    val forcedErr = tokenErrorOverride
                    if (forcedErr != null) {
                        sendJson(
                            socket,
                            400,
                            JSONObject()
                                .put("error", forcedErr.first)
                                .put("error_description", forcedErr.second),
                        )
                        return
                    }
                    val code = params["code"]
                    val issued = if (code != null) codes.remove(code) else null
                    val verifier = params["code_verifier"]
                    val verifierDigest = verifier?.let {
                        Base64.getUrlEncoder().withoutPadding().encodeToString(
                            MessageDigest.getInstance("SHA-256")
                                .digest(it.toByteArray(StandardCharsets.US_ASCII)),
                        )
                    }
                    if (
                        params["grant_type"] != "authorization_code" ||
                        issued == null ||
                        issued.clientId != params["client_id"] ||
                        issued.redirectUri != params["redirect_uri"] ||
                        issued.resource != params["resource"] ||
                        verifierDigest != issued.codeChallenge
                    ) {
                        sendJson(
                            socket,
                            400,
                            JSONObject()
                                .put("error", "invalid_grant")
                                .put("error_description", "The authorization code is invalid or expired."),
                        )
                        return
                    }
                    sendJson(
                        socket,
                        200,
                        JSONObject()
                            .put("access_token", issuedToken)
                            .put("token_type", tokenTypeOverride)
                            .put("expires_in", 2592000)
                            .put("scope", grantedScope),
                    )
                }
                path == "/oauth/mcp/revoke" && req.method == "POST" -> {
                    val params = parseForm(req.body)
                    lastRevokeParams.set(params)
                    sendEmpty(socket, 200)
                }
                else -> sendEmpty(socket, 404)
            }
        }

        private fun prmJson(): JSONObject = JSONObject()
            .put("resource", overrideResource ?: mcpUrl)
            .put("authorization_servers", JSONArray().put(overrideAuthServer ?: origin))
            .put("scopes_supported", JSONArray().put("orchestration:read").put("orchestration:operate"))
            .put("bearer_methods_supported", JSONArray().put("header"))
            .put("resource_name", "T3 Code")

        private fun parseForm(body: String): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            if (body.isBlank()) return map
            for (part in body.split('&')) {
                val eq = part.indexOf('=')
                if (eq > 0) {
                    val k = URLDecoder.decode(part.substring(0, eq), "UTF-8")
                    val v = URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                    map[k] = v
                }
            }
            return map
        }

        private fun sendJson(
            socket: Socket,
            status: Int,
            json: JSONObject,
            extraHeaders: Map<String, String> = emptyMap(),
        ) {
            val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
            val headers = buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ").append(bytes.size).append("\r\n")
                append("Cache-Control: no-store\r\n")
                for ((k, v) in extraHeaders) {
                    append(k).append(": ").append(v).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.ISO_8859_1)
            val out = socket.getOutputStream()
            out.write(headers)
            out.write(bytes)
            out.flush()
        }

        private fun sendEmpty(
            socket: Socket,
            status: Int,
            extraHeaders: Map<String, String> = emptyMap(),
        ) {
            val headers = buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n")
                append("Content-Length: 0\r\n")
                for ((k, v) in extraHeaders) {
                    append(k).append(": ").append(v).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.ISO_8859_1)
            val out = socket.getOutputStream()
            out.write(headers)
            out.flush()
        }

        private fun reasonPhrase(status: Int): String = when (status) {
            200 -> "OK"
            201 -> "Created"
            302 -> "Found"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            else -> "Error"
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            for (s in activeSockets) {
                runCatching { s.close() }
            }
            pool.shutdownNow()
        }
    }
}
