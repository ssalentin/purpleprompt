package dev.t3talk.direct

import dev.t3talk.Selection
import dev.t3talk.id
import dev.t3talk.security.DeviceCredentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in against a local T3 Code instance. Uses a fresh, short-lived one-use CLI approval
 * for the test browser. No real user's credential, project name, thread title or callback
 * URL is printed. The session is revoked even when a read assertion fails.
 */
class DirectIntegrationTest {
    private val base = "http://127.0.0.1:3773"
    private val browser by lazy {
        OkHttpClient.Builder().callTimeout(40, TimeUnit.SECONDS).followRedirects(false).build()
    }

    private val json = "application/json".toMediaType()

    private fun approve(): DeviceCredentials {
        val login = T3Login(clientName = "Purple Prompt local integration test")
        try {
            val url = login.begin("$base/mcp").toHttpUrl()
            check(url.host == "127.0.0.1" && url.port == 3773 && url.encodedPath == "/oauth/mcp/authorize")
            val params = JSONObject()
            for (key in url.queryParameterNames) params.put(key, url.queryParameter(key))
            val permissions = listOf("orchestration:read", "orchestration:operate", "settings:write", "source-control:write")
            val cli = ProcessBuilder(listOf("t3", "auth", "pairing", "create") +
                permissions.flatMap { listOf("--scope", it) } + listOf("--label", "Purple Prompt integration",
                    "--ttl", "2m", "--json")).start()
            if (!cli.waitFor(25, TimeUnit.SECONDS)) { cli.destroyForcibly(); error("Local T3 CLI timed out") }
            check(cli.exitValue() == 0) { "Local T3 approval unavailable. Exit " + cli.exitValue() }
            val code = JSONObject(cli.inputStream.bufferedReader().use { it.readText() }).getString("credential")
            val body = obj("authorization" to params, "decision" to obj("_tag" to "pairing-code",
                "access" to "full-access", "code" to code))
            val auth = Request.Builder().url("$base/oauth/mcp/decision")
                .post(body.toString().toRequestBody(json)).build()
            val callback = browser.newCall(auth).execute().use { decision ->
                assertEquals("T3 decision HTTP", 200, decision.code)
                JSONObject(decision.body.string()).getString("redirectTo").toHttpUrl()
            }
            val expected = params.getString("redirect_uri").toHttpUrl()
            check(callback.host == "127.0.0.1" && callback.port == expected.port && callback.encodedPath == expected.encodedPath)
            val redirected = CompletableFuture.supplyAsync {
                browser.newCall(Request.Builder().url(callback).build()).execute().use { it.code }
            }
            val device = login.finish()
            try { assertEquals(200, redirected.get(45, TimeUnit.SECONDS)) }
            catch (e: Throwable) { T3Login.revoke(device); throw e }
            return device
        } finally { login.cancel() }
    }

    @Test fun loginListAndCountWithLocalT3() {
        assumeTrue(System.getenv("TALK_DIRECT_TEST") == "1")
        val device = approve()
        val state = object : DirectStore {
            val map = mutableMapOf<String, String>()
            override fun read(name: String): String? = map[name]
            override fun write(name: String, data: String?) { if (data == null) map.remove(name) else map[name] = data }
            override fun clear() { map.clear() }
        }
        try {
            assertTrue(device.direct)
            val wire = T3Transport(device)
            val calls = mutableListOf<String>()
            val safe = object : DirectTransport {
                override fun call(name: String, args: JSONObject, cancel: android.os.CancellationSignal?): JSONObject {
                    check(name in setOf("t3_project_list", "orchestrator_capabilities", "t3_thread_list",
                        "t3_thread_read", "t3_pending_request")) { "Unexpected tool in read test" }
                    if (name == "t3_pending_request") check(args.getString("action") in setOf("list", "read"))
                    synchronized(calls) { calls.add(name) }
                    return wire.call(name, args, cancel)
                }
            }
            val api = DirectApi(device, state, safe)
            val catalog = api.catalog()
            assertTrue(catalog.projects.isNotEmpty())
            assertTrue(catalog.models.isNotEmpty())
            assertEquals("full-access", catalog.access)
            assertEquals("android", catalog.mode)
            val page = api.threads(settled = false)
            assertTrue(page.jobs.none { it.settled })
            val settled = api.threads(settled = true)
            assertTrue(settled.jobs.all { it.settled })
            val session = id()
            val choice = Selection(catalog.defaultProject, null, threadMode = "project")
            for (words in listOf("Wie viele Threads laufen gerade in T3?", "Und welche laufen gerade?")) {
                val answer = api.dispatch(session, id(), choice, words, "", true)
                assertFalse(answer.watching)
                assertEquals("mcp", answer.source)
                assertTrue(answer.text.isNotBlank())
            }
            val first = (page.jobs + settled.jobs).firstOrNull { it.parent == null && !it.waiting }
            if (first != null) {
                val detail = api.detail(first.id, full = true)
                assertEquals(first.id, detail.id)
                val history = api.history(first.id)
                check(history.messages.all { it.id.isNotBlank() })
            }
            println("Direct OAuth OK. Projects=" + catalog.projects.size + ", models=" + catalog.models.size +
                ", open page=" + page.jobs.size + ", settled page=" + settled.jobs.size + ", reads=" + calls.size)
        } finally {
            T3Login.revoke(device)
            val check = Request.Builder().url("$base/mcp").header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + device.token)
                .post("""{"jsonrpc":"2.0","id":4,"method":"tools/list","params":{}}""".toRequestBody(json)).build()
            browser.newCall(check).execute().use { assertEquals("Test credential still active", 401, it.code) }
        }
    }
}
