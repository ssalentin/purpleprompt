package dev.t3talk.direct

import android.os.CancellationSignal
import dev.t3talk.BuildConfig
import dev.t3talk.Problem
import dev.t3talk.security.DeviceCredentials
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal interface DirectTransport {
    fun call(name: String, args: JSONObject, cancel: CancellationSignal? = null): JSONObject
}

/** MCP Streamable HTTP against one OAuth resource. The OkHttp instance has no disk cache,
 * redirects or connection retries. A stale Mcp-Session-Id may be retried once on HTTP 404. */
internal class T3Transport(private val device: DeviceCredentials) : DirectTransport {
    private val address = T3Login.canonical(device.baseUrl)
    private class Session(val header: String?, val tools: Set<String>)
    private class Gone : IOException()
    private val setup = Any()
    @Volatile private var session: Session? = null

    init {
        require(device.direct && device.token.isNotBlank() && device.token.all { it.code in 33..126 })
    }

    private fun open(): Session = synchronized(setup) {
        session?.let { return it }
        var header: String? = null
        val init = request("initialize", obj("protocolVersion" to VERSION,
            "capabilities" to obj(), "clientInfo" to obj("name" to "Purple Prompt", "version" to BuildConfig.VERSION_NAME.removeSuffix("-dev"))),
            null, null) { header = it }
        if (init.string("protocolVersion") != VERSION) invalid()
        request("notifications/initialized", obj(), header, null)
        val allowed = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = request("tools/list", obj("cursor" to cursor), header, null)
            for (tool in page.rows("tools")) allowed += tool.string("name") ?: invalid()
            cursor = page.string("nextCursor")
            if (cursor != null && (!seen.add(cursor) || seen.size > 64)) invalid()
        } while (cursor != null)
        return Session(header, allowed).also { session = it }
    }

    override fun call(name: String, args: JSONObject, cancel: CancellationSignal?): JSONObject {
        repeat(2) { attempt ->
            cancel?.throwIfCanceled()
            val active = session ?: open()
            if (name !in active.tools) throw Problem("unsupported", "Dieses T3-Werkzeug ist nicht verfügbar.")
            val response = try {
                request("tools/call", obj("name" to name, "arguments" to args), active.header, cancel)
            } catch (_: Gone) {
                if (active.header == null || attempt != 0) throw Problem("t3_not_found", "T3 hat das Ziel nicht gefunden.")
                synchronized(setup) { if (session === active) session = null }
                return@repeat
            }
            val content = response.optJSONObject("structuredContent") ?: response.rows("content")
                .firstOrNull { it.string("type") == "text" }?.string("text")?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (response.optBoolean("isError")) upstream(content)
            return content ?: invalid()
        }
        invalid()
    }

    private fun request(method: String, params: JSONObject, header: String?, cancel: CancellationSignal?,
                        onSession: (String?) -> Unit = {}): JSONObject {
        val key = if (method == "notifications/initialized") null else UUID.randomUUID().toString()
        val body = obj("jsonrpc" to "2.0", "id" to key, "method" to method, "params" to params)
        val req = Request.Builder().url(address)
            .header("Accept", "application/json, text/event-stream")
            .header("Authorization", "Bearer " + device.token)
            .apply {
                if (method != "initialize") header("MCP-Protocol-Version", VERSION)
                if (header != null) header("Mcp-Session-Id", header)
            }.post(body.toString().toRequestBody(json)).build()
        val call = http.newCall(req)
        cancel?.setOnCancelListener(call::cancel)
        try {
            cancel?.throwIfCanceled()
            call.execute().use { reply ->
                when (reply.code) {
                    401 -> throw Problem("unpaired", "Die T3-Anmeldung ist abgelaufen. Bitte erneut anmelden.")
                    403 -> throw Problem("t3_forbidden", "T3 hat den Zugriff abgelehnt. Bitte die Freigabe prüfen.")
                    404 -> if (header != null && method == "tools/call") throw Gone() else invalid()
                    429 -> throw Problem("rate", "T3 ist ausgelastet. Bitte gleich erneut versuchen.")
                    200, 202, 204 -> Unit
                    else -> throw Problem("network", "T3 ist nicht erreichbar. Bitte die MCP-Adresse prüfen.")
                }
                val sessionId = reply.header("Mcp-Session-Id")
                if (sessionId != null && (sessionId.length !in 1..512 || sessionId.any { it.code !in 33..126 })) invalid()
                if (method == "initialize") onSession(sessionId)
                if (key == null && reply.code in listOf(202,204)) return obj()
                if (key == null || reply.code != 200) invalid()
                if (reply.body.contentLength() > MAX) invalid()
                val source = reply.body.source()
                if (source.request(MAX + 1L)) invalid()
                val text = try {
                    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(source.readByteArray())).toString()
                } catch (_: Exception) { invalid() }
                val frames = when (reply.header("Content-Type")?.substringBefore(";")?.trim()?.lowercase()) {
                    "application/json" -> listOf(text)
                    "text/event-stream" -> text.replace("\r\n", "\n").replace('\r','\n').split("\n\n")
                        .map { block -> block.lineSequence().filter { it.startsWith("data:") }
                            .joinToString("\n") { it.substring(5).removePrefix(" ") } }.filter(String::isNotBlank)
                    else -> invalid()
                }
                var answer: JSONObject? = null
                for (frame in frames) {
                    val message = runCatching { JSONObject(frame) }.getOrNull() ?: invalid()
                    if (message.string("jsonrpc") != "2.0") invalid()
                    if (!message.has("id") && message.string("method")?.startsWith("notifications/") == true) continue
                    if (message.string("id") != key || answer != null || message.has("method")) invalid()
                    if (message.has("error")) upstream(message.optJSONObject("error"))
                    answer = message.optJSONObject("result") ?: invalid()
                }
                return answer ?: invalid()
            }
        } catch (e: Problem) {
            throw e
        } catch (e: Gone) {
            throw e
        } catch (_: IOException) {
            cancel?.throwIfCanceled()
            throw Problem("network", "Keine Verbindung zu T3 Code. Bitte prüfe dein Netzwerk.")
        } finally {
            cancel?.setOnCancelListener(null)
        }
    }

    private fun upstream(payload: JSONObject?): Nothing = throw parseUpstreamProblem(payload)

    private fun invalid(): Nothing = throw Problem("protocol", "Unerwartete Antwort von T3 Code. Bitte die MCP-Adresse prüfen.")

    internal companion object {
        const val VERSION = "2025-06-18"
        const val MAX = 4L * 1024 * 1024
        val json = "application/json".toMediaType()
        val http = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).callTimeout(50, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS).retryOnConnectionFailure(false).followRedirects(false)
            .followSslRedirects(false).build()

        fun parseUpstreamProblem(payload: JSONObject?): Problem {
            val errorObj = payload?.optJSONObject("error")
            val tag = (errorObj?.string("code") ?: payload?.string("code")).orEmpty()
            val msg = (errorObj?.string("message") ?: payload?.string("message")).orEmpty()
            if ("not_found" in tag) return Problem("t3_not_found", "T3 hat diesen Thread nicht gefunden.")
            if ("denied" in tag || "forbidden" in tag) return Problem("t3_forbidden", "Bitte die T3-Zugriffsrechte prüfen.")
            if (msg.contains("modelSelection", ignoreCase = true) || msg.contains("default model", ignoreCase = true)) {
                return Problem("t3_model_required", "Wähle in den Einstellungen ein Modell für neue Threads.")
            }
            return Problem("tool", "T3 konnte die Anfrage nicht ausführen. Bitte prüfe die Aufgabe in T3 Code.")
        }
    }
}
