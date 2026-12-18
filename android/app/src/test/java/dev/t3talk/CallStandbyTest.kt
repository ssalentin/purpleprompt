package dev.t3talk

import android.os.CancellationSignal
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class CallStandbyTest {
    private class Peer : StandbyPeer, VoicePeer by DemoPeer() {
        var closed = 0
        var gathered = false
        var videoSlot = false
        var started = false
        lateinit var complete: (String?) -> Unit
        override fun prepareOffer(video: Boolean, gather: Boolean, done: (String?) -> Unit) {
            videoSlot = video
            gathered = gather
            complete = done
        }
        override fun shutdown(closeFrame: String?) { closed++ }
        override fun connect() { started = true }
        override fun primeMicrophone() = error("Must not capture")
        override fun microphone(enabled: Boolean) = error("Must not capture")
        override fun answer(sdp: String) = error("Must not activate")
    }

    private val demo = DemoApi(false)
    private var lifetime = 60_000L
    private var wait: CountDownLatch? = null
    @Volatile private var cancel: CancellationSignal? = null
    @Volatile private var calls = 0
    private val api = object : TalkApi by demo {
        override fun prepareConnection(sdp: String, voice: String, direct: Boolean, speech: Speech,
                                       cancel: CancellationSignal): ConnectionTicket {
            this@CallStandbyTest.cancel = cancel
            calls++
            check(sdp == "offer" && voice == "marin" && direct && speech.model == LIVE_12)
            wait?.await(3, TimeUnit.SECONDS)
            if (lifetime < 0) error("unsupported")
            return ConnectionTicket("sample-answer", lifetime)
        }
        override fun connect(sdp: String, voice: String, direct: Boolean, speech: Speech,
                             cancel: CancellationSignal, expectedMode: String?): Answer = error("Duplicate session")
    }
    private val key = CallPlan(api, 12, "marin", Speech(model = LIVE_12), true, video = true, instant = true)
    private val standby = CallStandby<Peer>()

    @After fun reset() {
        wait?.countDown()
        standby.clear()
        Talk.call = null
        Talk.catalog = null
        Talk.api = null
    }

    private fun stage(plan: CallPlan = key) = Peer().also { standby.stage(plan) { it } }

    @Test fun onlyTappingStartActivatesTheOriginalPeerOnce() {
        val peer = stage()
        assertTrue(peer.videoSlot && peer.gathered)
        assertFalse(standby.ready)
        peer.complete("offer")
        peer.complete("duplicate")
        until { standby.ready }
        standby.stage(key) { error("Repeated prepare on redraw") }
        assertFalse(peer.started)
        assertEquals(1, calls)
        val ready = checkNotNull(standby.take(key))
        assertSame(peer, ready.peer)
        assertEquals("offer", ready.sdp)
        assertEquals(Answer("sample-answer", false), ready.answer)
        assertNull(standby.take(key))
        advance(120_000)
        assertEquals(0, peer.closed)
        assertFalse(checkNotNull(cancel).isCanceled)
        assertFalse(ready.answer.toString().contains("sample-answer"))
    }

    @Test fun codexPreparesOnlyOnDeviceAndKeepsItsNormalSignalling() {
        val local = key.copy(instant = false, voice = "default")
        val peer = stage(local)
        peer.complete("local")
        assertTrue(standby.ready)
        assertFalse(peer.gathered || peer.started)
        val ready = checkNotNull(standby.take(local))
        assertNull(ready.answer)
        assertEquals("local", ready.sdp)
        assertEquals(0, calls)
    }

    @Test fun changedPlanDiscardsThePeerAndNeverActivatesStaleData() {
        for (different in listOf(key.copy(network = 9), key.copy(direct = false), key.copy(api = DemoApi(false)),
            key.copy(voice = "cedar"), key.copy(speech = key.speech.copy(eagerness = "low")),
            key.copy(instant = false), key.copy(video = false), null)) {
            val peer = stage()
            peer.complete("offer")
            until { standby.ready }
            assertNull(standby.take(different))
            assertEquals(1, peer.closed)
            assertFalse(standby.occupied)
        }
    }

    @Test fun aTapWhilePreparingDoesNotWaitOrRecycleTheSubmittedPeer() {
        wait = CountDownLatch(1)
        val old = stage()
        old.complete("offer")
        until { calls == 1 }
        assertNull(standby.take(key))
        assertTrue(checkNotNull(cancel).isCanceled)
        assertEquals(1, old.closed)
        val local = key.copy(instant = false)
        val next = stage(local)
        next.complete("fresh")
        wait?.countDown()
        old.complete(null)
        advance(500)
        val ready = checkNotNull(standby.take(local))
        assertEquals("fresh", ready.sdp)
        assertNull(ready.answer)
    }

    @Test fun cancellationTimeoutOrFailureSilentlyReturnsToTheStandardPath() {
        val first = stage()
        standby.clear()
        first.complete("too-late")
        assertEquals(0, calls)
        assertEquals(1, first.closed)
        val timeout = stage()
        advance(10_001)
        assertFalse(standby.occupied)
        assertEquals(1, timeout.closed)
        standby.stage(key) { error("Unexpected automatic retry") }
        assertNull(standby.take(key))
        val failed = stage()
        failed.complete(null)
        assertNull(standby.take(key))
        for (ms in listOf(-1L, 0L, 4000L, 5000L)) {
            lifetime = ms
            val invalid = stage()
            invalid.complete("offer")
            until { !standby.occupied }
            assertNull(standby.take(key))
            assertEquals(1, invalid.closed)
        }
    }

    @Test fun ticketIsDiscardedFiveSecondsEarlyAndIdleSlotsAreBounded() {
        lifetime = 9000L
        val short = stage()
        short.complete("offer")
        until { standby.ready }
        advance(4001)
        assertNull(standby.take(key))
        assertEquals(1, short.closed)
        val idle = stage(key.copy(instant = false))
        idle.complete("offer")
        advance(90_001)
        assertFalse(standby.occupied)
        assertEquals(1, idle.closed)
    }

    @Test fun activationSkipsHttpAndWaitsForSessionStartedBeforeControlMessages() {
        withCatalog(demo)
        val sent = mutableListOf<String>()
        val remote = mutableListOf<String>()
        lateinit var events: VoiceListener
        val peer = object : VoicePeer by DemoPeer() {
            override val startMethod = CallStart.INSTANT
            override fun connect() { events.offer("offer", Answer("sample-answer", false)) }
            override fun answer(sdp: String) { remote += sdp }
            override fun send(text: String) { sent += JSONObject(text).getString("type") }
        }
        val call = LiveCall(api, key.voice, { events = it; peer }, {}, { fail(it) }, speech = key.speech)
        try {
            call.start()
            call.start()
            advance(1000)
            assertEquals(listOf("sample-answer"), remote)
            assertEquals(CallStart.INSTANT, call.startMethod)
            assertNull(call.sessionSettings)
            assertTrue(sent.isEmpty())
            events.event("""{"type":"session.started","session":{"model":"gpt-live-1.2"}}""")
            advance(100)
            assertEquals(LIVE_12, call.sessionSettings?.model)
            assertEquals(listOf("session.instructions.append"), sent)
        } finally { call.close() }
    }
}
