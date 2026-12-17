package dev.t3talk

import dev.t3talk.security.DeviceCredentials
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Opt in explicitly. This uses real voice quota and launches a real T3 job in the project you choose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class LiveIntegrationTest {
    private fun env(name: String) = requireNotNull(System.getenv(name)) { "Set $name" }

    @Test fun realSpokenRoundTrip() {
        assumeTrue(System.getenv("TALK_LIVE_TEST") == "1")
        val metadata = System.getenv("TALK_TEST_METADATA") == "1"
        val expected = env("TALK_EXPECT")
        // A one-syllable answer can be shorter than 400 ms. Require both the matching
        // spoken transcript and significant non-silent 20 ms frames after the result.
        val audibleFrames = (expected.length * 2).coerceIn(6, 20)
        val url = env("TALK_URL")
        require(url.startsWith("https://") || url.startsWith("http://127.0.0.1:"))
        val gateway = Gateway(DeviceCredentials(url, File(env("TALK_TOKEN_FILE")).readText().trim()))
        val receipts = java.util.concurrent.CopyOnWriteArrayList<Dispatch>()
        val api = object : TalkApi by gateway {
            override fun dispatch(session: String, key: String, target: Selection, message: String, context: String, direct: Boolean): Dispatch {
                if (metadata) {
                    // This test must never dispatch a misheard instruction to an agent.
                    check(Regex("(?i)wie viele (?:threads|threats|triads|treads|threds|treds) laufen " +
                        "(?:jetzt )?gerade in (?:t ?3|tee drei|t drei)(?:[ -]?code)?[?.! ]*").matches(message.trim()))
                }
                return gateway.dispatch(session, key, target, message, context, direct).also(receipts::add)
            }
        }
        val catalog = api.catalog()
        val target = catalog.projects.single { it.title == env("TALK_TEST_PROJECT") }
        val model = System.getenv("TALK_TEST_MODEL")?.let { name -> catalog.models.single { it.model == name } }
        val autoSettle = System.getenv("TALK_TEST_SETTLE")
        if (autoSettle != null) {
            Talk.initialize(org.robolectric.RuntimeEnvironment.getApplication())
            until { !Talk.loading }
            Talk.settle(autoSettle)
        }
        Talk.catalog = catalog
        Talk.projectId = target.id
        Talk.agent = model
        Talk.target = null
        Talk.api = null // isolate the call's HTTP traffic from background dashboard refreshes
        val builder = ProcessBuilder(env("TALK_PYTHON"), "../../scripts/rtc-peer.py", env("TALK_WAV"))
        builder.environment().clear()
        builder.environment()["PATH"] = "/usr/local/bin:/usr/bin:/bin"
        builder.redirectError(ProcessBuilder.Redirect.INHERIT)
        val native = builder.start()
        val events = LinkedBlockingQueue<JSONObject>()
        val frames = native.outputStream.bufferedWriter()
        thread(isDaemon = true) {
            native.inputStream.bufferedReader().useLines { stream -> stream.forEach { events.put(JSONObject(it)) } }
        }
        var deliveries = 0
        var sentAt = -1
        var audible = 0
        var spoken = ""
        var mic = false
        var closed = false
        var failure: String? = null
        var finished = false
        val peer = object : VoicePeer {
            fun post(type: String, data: Any) {
                frames.write(JSONObject().put("type", type).put("data", data).toString())
                frames.newLine()
                frames.flush()
            }
            override fun connect() = Unit
            override fun microphone(enabled: Boolean) { mic = enabled; post("mic", enabled) }
            override fun answer(sdp: String) = post("answer", sdp)
            override fun send(text: String) {
                val frame = JSONObject(text)
                val kind = frame.optString("type")
                val speakable = kind == "session.commentary.append" ||
                    kind in setOf("session.context.append", "delegation.context.append") && frame.optString("channel") == "speakable"
                // A direct turn can produce a session-level answer without a delegation id.
                // Exclude the proactive greeting, which always precedes the first receipt.
                if (speakable && receipts.isNotEmpty()) {
                    deliveries++
                    println("Voice test, result path " + kind + ", expected in result " +
                        text.contains(expected, ignoreCase = true))
                    if (text.contains(expected, ignoreCase = true)) {
                        sentAt = audible
                        spoken = ""
                    }
                }
                post("send", text)
            }
            override fun shutdown(closeFrame: String?) = post("close", closeFrame ?: "")
        }
        val direct = System.getenv("TALK_TEST_DIRECT") == "1"
        val call = LiveCall(api, catalog.voices.first(), { peer }, {}, { failure = it; finished = true }, directMode = direct)
        val started = System.nanoTime()
        fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        var last = 0L
        var complete = false
        var progress = -1
        var completedAt = 0L
        try {
            call.start()
            while (elapsed() < (if (metadata) 40000 else 150000) && !finished) {
                val event = events.poll(35, TimeUnit.MILLISECONDS)
                val now = elapsed()
                advance((now - last).coerceAtLeast(1))
                last = now
                if (event != null) {
                    when (event.getString("type")) {
                        "offer" -> call.offer(event.getString("data"))
                        "audio" -> audible = event.getInt("data")
                        "event" -> {
                            val raw = event.getString("data")
                            val frame = JSONObject(raw)
                            when (frame.getString("type")) {
                                "output_transcript.added" -> spoken += frame.getJSONObject("item").getString("text")
                                "session.output_transcript.delta" -> spoken += frame.getString("delta")
                                "session.closed" -> closed = true
                                "error" -> error("Voice provider rejected a client event")
                            }
                            call.event(raw)
                        }
                        "network" -> when (event.getString("data")) {
                            "connected" -> call.network(true)
                            "disconnected" -> call.network(false)
                            "failed" -> error("RTC connection failed")
                        }
                    }
                }
                if (!native.isAlive && events.isEmpty()) error("RTC driver exited")
                if (progress != call.busy) {
                    progress = call.busy
                    println("Voice test, " + elapsed() + " ms, active work " + progress)
                }
                if (metadata && deliveries > 0) require(receipts.singleOrNull()?.source == "mcp") { "Expected a direct MCP answer" }
                if (call.busy == 0 && receipts.isNotEmpty() && completedAt == 0L) completedAt = now
                if (completedAt > 0 && now - completedAt > 23000) break
                if (sentAt >= 0 && spoken.contains(expected, ignoreCase = true) && audible - sentAt >= audibleFrames) {
                    complete = true
                    break
                }
            }
            println("Voice test, expected in speech " + spoken.contains(expected, ignoreCase = true) +
                ", frames since result " + (if (sentAt >= 0) audible - sentAt else 0))
            assertNull(failure)
            assertTrue("No microphone enable after session.started", mic)
            assertTrue("No expected T3 result in the voice transcript and audio", complete)
            assertEquals("Unexpected number of spoken deliveries", 1, deliveries)
            assertEquals(0, call.busy)
            assertEquals("One voice request", 1, receipts.size)
        } finally {
            call.close()
            frames.close()
            if (!native.waitFor(5, TimeUnit.SECONDS)) native.destroyForcibly()
            closed = closed || events.any {
                it.optString("type") == "event" && JSONObject(it.getString("data")).optString("type") == "session.closed"
            }
            Talk.api = null
            Talk.catalog = null
            Talk.agent = null
        }
        assertTrue("Missing close receipt", closed)
        if (metadata) {
            val result = receipts.single()
            assertEquals("mcp", result.source)
            assertFalse(result.watching)
            assertNull(result.id)
            assertEquals(0, call.jobs.size)
            println("Voice test, direct MCP reply, no thread, audible frames " + (audible - sentAt))
            return
        }
        assertEquals("Only the accepted T3 job belongs in the call", 1, call.jobs.size)
        if (autoSettle == "lookups" || autoSettle == "all") {
            val job = call.jobs.entries.single()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(16)
            var seen = false
            while (!seen && System.nanoTime() < until) {
                seen = api.detail(job.id, job.runId).settled
                if (!seen) Thread.sleep(800)
            }
            assertTrue("Auto-Settle did not reach T3 after hangup", seen)
            println("Settled exactly one new voice thread")
        }
        println("Voice test passed, audible frames after T3 result " + (audible - sentAt) + ", closed " + closed)
    }
}
