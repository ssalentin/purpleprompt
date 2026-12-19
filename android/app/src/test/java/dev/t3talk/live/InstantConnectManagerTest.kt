package dev.t3talk.live

import android.os.CancellationSignal
import dev.t3talk.LIVE_12
import dev.t3talk.Speech
import org.junit.Assert.*
import org.junit.Test

class InstantConnectManagerTest {
    private class FakePeer : InstantPeerPort {
        var offerCallback: ((String) -> Unit)? = null
        var errorCallback: ((String) -> Unit)? = null
        var discarded = false
        var preparedWithDcid: Int? = null
        override fun prepareOffer(videoRequested: Boolean, dcid: Int?, onOffer: (String) -> Unit, onError: (String) -> Unit) {
            preparedWithDcid = dcid
            offerCallback = onOffer
            errorCallback = onError
        }
        override fun discard() { discarded = true }
    }

    private class ScheduledTask(val delayMs: Long, val task: () -> Unit) {
        var cancelled = false
    }

    @Test fun warmsRefreshesTakesOnceAndDiscardsOnBackgroundOrConfigChange() {
        val peers = mutableListOf<FakePeer>()
        val scheduled = mutableListOf<ScheduledTask>()
        var nowSec = 1000L
        var prepareCalls = 0
        var refreshCalls = 0
        var refreshReply: RefreshResult = RefreshResult.Kept(1500L)
        val manager = InstantConnectManager(
            createPeer = { FakePeer().also { peers.add(it) } },
            signalling = object : InstantSignalling {
                override fun prepare(apiKey: String, sdp: String, config: InstantConfig, speech: Speech, registerCancel: (() -> Unit) -> Unit): InstantTicket {
                    prepareCalls++
                    return InstantTicket("t$prepareCalls", nowSec + 300L, "v=0\r\na=ans$prepareCalls")
                }
                override fun refresh(apiKey: String, ticketId: String, sdp: String, config: InstantConfig, speech: Speech, registerCancel: (() -> Unit) -> Unit): RefreshResult {
                    refreshCalls++
                    return refreshReply
                }
            },
            executor = object : InstantExecutor {
                override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) = done(runCatching(work))
            },
            schedule = { delay, task -> ScheduledTask(delay, task).also { scheduled.add(it) } },
            cancelScheduled = { (it as ScheduledTask).cancelled = true },
            nowEpochSec = { nowSec },
        )

        val cfg = InstantConfig("fp1", "nuri", direct = false, model = LIVE_12, speechSignature = "{}", video = true, standbyIdleSec = 30)
        manager.warm("sk-proj-fake1234567890123456", cfg, Speech(model = LIVE_12))
        assertEquals(InstantStatus.PREPARING, manager.status)
        assertEquals(4, peers.last().preparedWithDcid)

        peers.last().offerCallback?.invoke("v=0\r\noffer1")
        assertEquals(InstantStatus.READY, manager.status)
        assertEquals(1, prepareCalls)

        // Refresh fires with 200 Kept
        val refreshTimer = scheduled.last()
        assertEquals(240_000L, refreshTimer.delayMs)
        refreshTimer.task()
        assertEquals(1, refreshCalls)
        assertEquals(InstantStatus.READY, manager.status)

        // Take once returns the prepared call and clears the slot
        val taken = manager.takeIfReady(cfg)
        assertNotNull(taken)
        assertEquals("v=0\r\na=ans1", taken!!.ticket.sdp)
        assertNull(manager.takeIfReady(cfg))
        assertEquals(InstantStatus.IDLE, manager.status)

        // Config change discards stale ticket
        manager.warm("sk-proj-fake1234567890123456", cfg, Speech(model = LIVE_12))
        peers.last().offerCallback?.invoke("v=0\r\noffer2")
        val p2 = peers.last()
        assertNull(manager.takeIfReady(cfg.copy(voice = "juni")))
        assertTrue(p2.discarded)

        // Background grace window discards staged peer
        manager.warm("sk-proj-fake1234567890123456", cfg, Speech(model = LIVE_12))
        peers.last().offerCallback?.invoke("v=0\r\noffer3")
        val p3 = peers.last()
        manager.backgrounded()
        assertFalse(p3.discarded)
        scheduled.last().task()
        assertTrue(p3.discarded)
        assertEquals(InstantStatus.IDLE, manager.status)
    }

    @Test fun deliversStateTransitionsAndRefreshSchedulingOnCallbackThreadNotWorkerThread() {
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "instant-worker") }
        val mainSim = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "instant-main") }
        try {
            val callbackThreads = java.util.concurrent.CopyOnWriteArrayList<String>()
            val scheduleThreads = java.util.concurrent.CopyOnWriteArrayList<String>()
            val refreshArmed = java.util.concurrent.CountDownLatch(1)
            val peer = FakePeer()
            val manager = InstantConnectManager(
                createPeer = { peer },
                signalling = object : InstantSignalling {
                    override fun prepare(apiKey: String, sdp: String, config: InstantConfig, speech: Speech, registerCancel: (() -> Unit) -> Unit): InstantTicket {
                        assertEquals("instant-worker", Thread.currentThread().name)
                        return InstantTicket("t1", 2000L, "v=0\r\na=ans1")
                    }
                    override fun refresh(apiKey: String, ticketId: String, sdp: String, config: InstantConfig, speech: Speech, registerCancel: (() -> Unit) -> Unit): RefreshResult {
                        return RefreshResult.Kept(2500L)
                    }
                },
                executor = object : InstantExecutor {
                    override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
                        worker.execute {
                            val result = runCatching(work)
                            mainSim.execute { done(result) }
                        }
                    }
                },
                schedule = { delay, task ->
                    scheduleThreads.add(Thread.currentThread().name)
                    ScheduledTask(delay, task).also { refreshArmed.countDown() }
                },
                cancelScheduled = {},
                nowEpochSec = { 1000L },
                onStateChanged = { callbackThreads.add(Thread.currentThread().name) },
            )

            val cfg = InstantConfig("fp1", "nuri", direct = false, model = LIVE_12, speechSignature = "{}", video = true, standbyIdleSec = null)
            manager.warm("sk-proj-fake1234567890123456", cfg, Speech(model = LIVE_12))
            peer.offerCallback?.invoke("v=0\r\noffer1")

            assertTrue("Expected refresh timer to be armed after READY", refreshArmed.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("onStateChanged must never run on worker thread", "instant-worker" in callbackThreads)
            assertFalse("schedule must never run on worker thread", "instant-worker" in scheduleThreads)
            assertTrue("READY transition must run on callback thread", "instant-main" in callbackThreads)
            assertTrue("Refresh schedule must run on callback thread", "instant-main" in scheduleThreads)
            assertEquals(InstantStatus.READY, manager.status)
        } finally {
            worker.shutdownNow()
            mainSim.shutdownNow()
        }
    }
}
