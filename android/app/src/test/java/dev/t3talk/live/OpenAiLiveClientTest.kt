package dev.t3talk.live

import dev.t3talk.LIVE_12
import dev.t3talk.Problem
import dev.t3talk.Speech
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class OpenAiLiveClientTest {
    private lateinit var client: OpenAiLiveClient
    private var lastPath = ""
    private var lastMethod = ""
    private var lastAuth = ""
    private var lastBody = ""
    private var nextStatus = 200
    private var nextBody = "{}"

    @Before fun setUp() {
        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                lastPath = req.url.encodedPath
                lastMethod = req.method
                lastAuth = req.header("Authorization").orEmpty()
                lastBody = req.body?.let { body ->
                    Buffer().also { body.writeTo(it) }.readUtf8()
                }.orEmpty()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(nextStatus)
                    .message("OK")
                    .body(nextBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        client = OpenAiLiveClient("https://api.openai.test", fakeHttp)
    }

    @Test fun voiceCatalogHas48UniqueVoicesWithGermanDefault() {
        assertEquals(48, OpenAiLiveClient.voiceIds.size)
        assertEquals(48, OpenAiLiveClient.voiceIds.toSet().size)
        assertEquals("nuri", OpenAiLiveClient.DEFAULT_VOICE)
        assertTrue("nuri" in OpenAiLiveClient.voiceIds)
        assertTrue("bailin" in OpenAiLiveClient.voiceIds)
        assertTrue("senda" in OpenAiLiveClient.voiceIds)
    }

    @Test fun buildSessionPayloadSetsLive12FieldsAndQuietDelegation() {
        val speech = Speech(language = "de", model = LIVE_12, eagerness = "low", reactions = "quiet")
        val payload = OpenAiLiveClient.buildSessionPayload("juni", direct = false, speech = speech, video = true, standbyIdleSec = 30)
        assertEquals(LIVE_12, payload.getString("model"))
        assertEquals("juni", payload.getJSONObject("audio").getJSONObject("output").getString("voice"))
        assertEquals("low", payload.getString("speech_eagerness"))
        assertFalse(payload.getBoolean("store"))
        assertEquals(800, payload.getJSONObject("delegation").getInt("acknowledgement_delay_ms"))
        assertEquals("speech", payload.getJSONObject("wake_policy").getString("type"))
        assertEquals(30, payload.getInt("idle_timeout_s"))
        assertTrue(payload.getString("instructions").contains("Kameraregeln"))
        assertTrue(payload.getString("instructions").contains("Projektliste"))
    }

    @Test fun validateKeyUsesReadOnlyModelEndpoint() {
        nextStatus = 200
        nextBody = """{"id":"gpt-live-1.2"}"""
        val ok = client.validateKey("sk-proj-fake1234567890123456")
        assertEquals("GET", lastMethod)
        assertEquals("/v1/models/gpt-live-1.2", lastPath)
        assertEquals("Bearer sk-proj-fake1234567890123456", lastAuth)
        assertTrue(ok.valid)
        assertTrue(ok.supportsLive12)

        nextStatus = 401
        nextBody = """{"error":{"code":"invalid_api_key"}}"""
        val err = assertThrows(Problem::class.java) { client.validateKey("sk-proj-bad12345678901234567") }
        assertEquals("openai_auth", err.code)
    }

    @Test fun createSessionAndInstantConnectHandle201And200Refresh() {
        nextStatus = 201
        nextBody = """{"session":{"id":"live_123"},"transport":{"type":"webrtc","sdp":"v=0\r\na=answer"}}"""
        val ans = client.createSession(
            apiKey = "sk-proj-fake1234567890123456",
            sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111",
            voice = "nuri",
            direct = false,
            speech = Speech(model = LIVE_12),
            video = true,
            dcid = 4,
            standbyIdleSec = 30,
        )
        assertEquals("/v1/live/sessions", lastPath)
        assertEquals("live_123", ans.sessionId)
        assertEquals(4, JSONObject(lastBody).getJSONObject("transport").getInt("dcid"))

        nextStatus = 201
        nextBody = """{"id":"ticket_1","expires_at":1800000000,"transport":{"type":"webrtc","sdp":"v=0\r\na=saved"}}"""
        val ticket = client.prepareConnection(
            apiKey = "sk-proj-fake1234567890123456",
            sdp = "v=0\r\noffer",
            voice = "nuri",
            direct = false,
            speech = Speech(model = LIVE_12),
            video = false,
            dcid = 4,
        )
        assertEquals("/v1/live/connections", lastPath)
        assertEquals("ticket_1", ticket.id)
        assertEquals(1800000000L, ticket.expiresAtEpochSec)

        // Refresh returns 200 -> kept
        nextStatus = 200
        nextBody = """{"id":"ticket_1","expires_at":1800018000}"""
        val kept = client.refreshConnection("sk-proj-fake1234567890123456", "ticket_1", "v=0\r\noffer", "nuri", false, Speech(model = LIVE_12), false, dcid = 4)
        assertEquals("/v1/live/connections/ticket_1", lastPath)
        assertEquals(RefreshResult.Kept(1800018000L), kept)

        // Refresh returns 201 -> replaced
        nextStatus = 201
        nextBody = """{"id":"ticket_2","expires_at":1800020000,"transport":{"type":"webrtc","sdp":"v=0\r\na=new"}}"""
        val replaced = client.refreshConnection("sk-proj-fake1234567890123456", "ticket_1", "v=0\r\noffer", "nuri", false, Speech(model = LIVE_12), false, dcid = 4)
        assertTrue(replaced is RefreshResult.Replaced && replaced.ticket.id == "ticket_2")
    }

    @Test fun summarizeTaskTitleUsesFastModelRedactsPrivateDataFallsBackAndSkipsCredentials() {
        val requests = mutableListOf<Pair<String, String>>()
        val fallbackHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val bodyStr = req.body?.let { b -> Buffer().also { b.writeTo(it) }.readUtf8() }.orEmpty()
                requests.add(req.url.encodedPath to bodyStr)
                val model = runCatching { JSONObject(bodyStr).optString("model") }.getOrNull().orEmpty()
                val (code, reply) = if (model == "gpt-5.4-mini" && bodyStr.contains("FALLBACK")) {
                    404 to """{"error":{"code":"model_not_found"}}"""
                } else {
                    200 to """{"choices":[{"message":{"content":"\"Rothaus-Webseite aufrufen.\""}}]}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Not Found")
                    .body(reply.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val testClient = OpenAiLiveClient("https://api.openai.test", fallbackHttp)

        // Credentials never hit the network.
        assertNull(testClient.summarizeTaskTitle("sk-proj-fake1234567890123456", "Mein Passwort ist geheim"))
        assertTrue(requests.isEmpty())

        // Primary model redacts email/URL and cleans quotes + trailing period.
        val title = testClient.summarizeTaskTitle(
            apiKey = "sk-proj-fake1234567890123456",
            message = "Schreib an alice@example.org wegen https://example.org/beer",
            context = "Assistant: Rothaus Tannenzäpfle",
        )
        assertEquals("Rothaus-Webseite aufrufen", title)
        assertEquals(1, requests.size)
        val firstPayload = JSONObject(requests[0].second)
        assertEquals("gpt-5.4-mini", firstPayload.getString("model"))
        assertFalse(firstPayload.getBoolean("store"))
        assertFalse(requests[0].second.contains("alice@example.org"))
        assertFalse(requests[0].second.contains("https://example.org/beer"))

        // 404 falls back silently to gpt-4o-mini.
        requests.clear()
        val fallbackTitle = testClient.summarizeTaskTitle("sk-proj-fake1234567890123456", "FALLBACK test")
        assertEquals("Rothaus-Webseite aufrufen", fallbackTitle)
        assertEquals(2, requests.size)
        assertEquals("gpt-5.4-mini", JSONObject(requests[0].second).getString("model"))
        assertEquals("gpt-4o-mini", JSONObject(requests[1].second).getString("model"))
    }
}
