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
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Opt in explicitly. This uses real voice quota and launches a real T3 job in the project you choose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class LiveIntegrationTest {
    private fun env(name: String) = requireNotNull(System.getenv(name)) { "Set $name" }

    // Put the first part of the test sentence through precisely the same 10 ms callback
    // as the Android recorder. The network peer receives only the release side of the gate.
    private fun earlySpeech(input: String, ms: Int): String {
        require(ms in 10..33000 && ms % 10 == 0)
        val pcm = Base64.getDecoder().decode(input)
        val gate = CaptureGate({}, {}, { error("Opening audio rejected") })
        val result = ByteArrayOutputStream()
        val block = ByteArray(960)
        gate.prime()
        repeat((pcm.size + 959) / 960 + ms / 10 + 20) { i ->
            block.fill(0)
            val offset = i * block.size
            if (offset < pcm.size) pcm.copyInto(block, 0, offset, minOf(pcm.size, offset + block.size))
            if (i == ms / 10) gate.live()
            gate.process(ByteBuffer.wrap(block), block.size, true)
            if (i < ms / 10) check(block.all { it == 0.toByte() }) else result.write(block)
        }
        gate.discard()
        println("Voice test, first " + ms + " ms captured before session readiness")
        return Base64.getEncoder().encodeToString(result.toByteArray())
    }

    @Test fun realSpokenRoundTrip() {
        assumeTrue(System.getenv("TALK_LIVE_TEST") == "1")
        val metadata = System.getenv("TALK_TEST_METADATA") == "1"
        val goodbye = System.getenv("TALK_TEST_FAREWELL") == "1"
        val expectMain = System.getenv("TALK_TEST_MAIN") == "1"
        val expected = if (goodbye) "" else env("TALK_EXPECT")
        // A one-syllable answer can be shorter than 400 ms. Require both the matching
        // spoken transcript and significant non-silent 20 ms frames after the result.
        val audibleFrames = (expected.length * 2).coerceIn(6, 20)
        val url = env("TALK_URL")
        require(url.startsWith("https://") || url.startsWith("http://127.0.0.1:"))
        val gateway = Gateway(DeviceCredentials(url, File(env("TALK_TOKEN_FILE")).readText().trim()))
        val receipts = java.util.concurrent.CopyOnWriteArrayList<Dispatch>()
        val attempted = java.util.concurrent.atomic.AtomicBoolean()
        val api = object : TalkApi by gateway {
            override fun dispatch(session: String, key: String, target: Selection, message: String, context: String, direct: Boolean): Dispatch {
                check(!goodbye) { "A farewell must never start work in T3" }
                if (metadata) {
                    attempted.set(true)
                    // This test must never dispatch a misheard instruction to an agent.
                    if (System.getenv("TALK_TEST_SHOW_FIXTURE") == "1") println("Fixture request " + message.take(120))
                    check(Regex("(?i)wie viele (?:threads|threats|triads|triaths|triathlons|treads|threds|treds) ?laufen " +
                        "(?:jetzt )?ge?rade in (?:t ?3|tee drei|t drei)(?:[ -]?code)?[?.! ]*").matches(message.trim()))
                }
                return gateway.dispatch(session, key, target, message, context, direct).also(receipts::add)
            }
        }
        val catalog = api.catalog()
        val target = catalog.projects.single { it.title == env("TALK_TEST_PROJECT") }
        val model = System.getenv("TALK_TEST_MODEL")?.let { name ->
            catalog.models.single { it.model == name }.let { model ->
                val effort = System.getenv("TALK_TEST_EFFORT")
                require(effort == null || effort in model.levels)
                model.copy(effort = effort)
            }
        }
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
        Talk.sideNext = !expectMain && !metadata && !goodbye && (autoSettle == "lookups" || autoSettle == "all")
        Talk.api = null // isolate the call's HTTP traffic from background dashboard refreshes
        val early = System.getenv("TALK_TEST_EARLY_MS")?.toInt()
        val builder = ProcessBuilder(env("TALK_PYTHON"), "../../scripts/rtc-peer.py",
            env("TALK_WAV"), if (early == null) "normal" else "early")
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
            override fun shutdown(closeFrame: String?, onFinalEvent: ((String) -> Unit)?) = post("close", closeFrame ?: "")
        }
        val direct = when (System.getenv("TALK_TEST_DIRECT")) {
            "1" -> true
            "0" -> false
            else -> null
        }
        val call = LiveCall(api, catalog.voices.first(), { peer }, {}, { failure = it; finished = true }, directMode = direct)
        val started = System.nanoTime()
        fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        var last = 0L
        var complete = false
        var progress = -1
        var completedAt = 0L
        var lastSoundAt = 0L
        var signoff = false
        try {
            call.start()
            if (early != null) {
                call.capturing()
                repeat(2) { call.level(.75f) }
            }
            while (elapsed() < (if (metadata || goodbye) 40000 else 150000) && !finished) {
                val event = events.poll(35, TimeUnit.MILLISECONDS)
                val now = elapsed()
                advance((now - last).coerceAtLeast(1))
                last = now
                if (event != null) {
                    when (event.getString("type")) {
                        "fixture" -> peer.post("fixture", earlySpeech(event.getString("data"), requireNotNull(early)))
                        "offer" -> call.offer(event.getString("data"))
                        "audio" -> {
                            audible = event.getInt("data")
                            lastSoundAt = now
                            call.playback(.5f)
                        }
                        "event" -> {
                            val raw = event.getString("data")
                            val frame = JSONObject(raw)
                            when (frame.getString("type")) {
                                "input_transcript.added", "session.input_transcript.delta" -> if (goodbye && !signoff) {
                                    signoff = true
                                    spoken = ""
                                    sentAt = audible
                                }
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
                if (metadata && attempted.get() && call.busy == 0 && receipts.isEmpty())
                    error("The fixed metadata request was misheard or rejected before reaching T3")
                if (metadata && deliveries > 0) require(receipts.singleOrNull()?.source == "mcp") { "Expected a direct MCP answer" }
                if (call.busy == 0 && receipts.isNotEmpty() && completedAt == 0L) completedAt = now
                if (completedAt > 0 && now - completedAt > 23000) break
                if (!goodbye && sentAt >= 0 && spoken.contains(expected, ignoreCase = true) && audible - sentAt >= audibleFrames) {
                    complete = true
                    break
                }
            }
            if (!goodbye) println("Voice test, expected in speech " + spoken.contains(expected, ignoreCase = true) +
                ", frames since result " + (if (sentAt >= 0) audible - sentAt else 0))
            assertNull(failure)
            if (goodbye) {
                val trailing = elapsed() - lastSoundAt
                assertTrue("Expected a recognized farewell", signoff && call.finishing && finished)
                assertFalse("Mic should be off", mic)
                val byeWords = Regex("(?i)tsch[üua]|ciao|bis (?:bald|dann|zum|später|morgen)|wiederhören|wiedersehen|" +
                    "mach.{0,6} gut|schönen (?:tag|abend)|gute (?:fahrt|nacht)|gern|ebenso|dir auch|goodbye|bye|see you|take care")
                assertTrue("Expected a farewell in the assistant transcript", byeWords.containsMatchIn(spoken))
                assertTrue("No audible sign-off", audible - sentAt >= 6)
                assertTrue("Speech tail cut short", trailing >= 650)
                assertTrue("Unexpected dispatch", receipts.isEmpty())
                println("Voice test, goodbye, audible frames " + (audible - sentAt) + ", trailing ms " + trailing)
            } else {
                assertTrue("No microphone enable after session.started", mic)
                assertTrue("No expected T3 result in the voice transcript and audio", complete)
                assertEquals("Unexpected number of spoken deliveries", 1, deliveries)
                assertEquals(0, call.busy)
                assertEquals("One voice request", 1, receipts.size)
            }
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
            Talk.sideNext = false
        }
        assertTrue("Missing close receipt", closed)
        if (goodbye) return
        if (expectMain) {
            val result = receipts.single()
            assertTrue("Expected the durable project thread", result.main)
            assertFalse("Must not auto-settle a main", result.autoSettle)
            val previous = catalog.mainThreads?.get(target.id)
            assertNotNull(result.id)
            if (previous != null) assertEquals(previous, result.id)
            assertEquals(result.id, api.catalog().mainThreads?.get(target.id))
            println("Voice test, main thread persisted, reused " + (previous != null))
        }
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
        if (!expectMain && (autoSettle == "lookups" || autoSettle == "all")) {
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
