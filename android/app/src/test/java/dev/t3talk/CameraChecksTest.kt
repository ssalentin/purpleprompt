package dev.t3talk

import android.os.CancellationSignal
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class CameraChecksTest {
    @Test fun rotatedSnapshotStartsWithLumaEvenWhenWebRtcLeavesTheCursorAtV() {
        val rotated = ByteBuffer.allocateDirect(12)
        rotated.put(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 41, 42, 91, 92))
        rotated.position(10)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 91, 41, 92, 42), rotatedNv21(rotated, 8))
        assertEquals(10, rotated.position())
    }

    private val source = DemoCamera()
    private val sent = AtomicInteger()
    private val speech = mutableListOf<String>()
    private val guidance = mutableListOf<String>()
    private var visible = true
    private var read: (CancellationSignal) -> String = { "A test card." }
    private val api = object : TalkApi by DemoApi() {
        override fun describe(jpeg: ByteArray, cancel: CancellationSignal): String {
            sent.incrementAndGet()
            return read(cancel)
        }
    }
    private fun checks(subscription: Boolean = true) = CameraChecks(api, source, subscription,
        { visible }, { guidance += it }, { speech += it })

    @Test fun explicitObservationSendsAtMostFiveImagesAndExpires() {
        val camera = checks()
        advance(60000)
        assertEquals(0, sent.get())
        camera.watch()
        camera.watch()
        until { !camera.inspecting }
        assertEquals(1, sent.get())
        for (next in 2..5) {
            source.color += 25
            advance(12000)
            until { !camera.inspecting }
            assertEquals(next, sent.get())
        }
        assertTrue(camera.watching)
        advance(12010)
        assertFalse(camera.watching)
        assertEquals(5, sent.get())
        assertEquals(5, speech.size)
        assertTrue(speech.last().contains("meaningful changes"))
        assertTrue(guidance.single().contains("Observation ended"))
        advance(60000)
        assertEquals(5, sent.get())
    }

    @Test fun unchangedFramesStayOnPhoneAndStoppingRevokesPendingWork() {
        val camera = checks()
        camera.watch()
        until { !camera.inspecting }
        source.color += 2
        advance(18000)
        assertEquals(1, sent.get())
        val release = CountDownLatch(1)
        val canceled = CountDownLatch(1)
        read = { signal ->
            signal.setOnCancelListener { canceled.countDown() }
            release.await(3, TimeUnit.SECONDS)
            "Must be ignored."
        }
        source.color += 40
        advance(2600)
        until { sent.get() == 2 }
        camera.stop()
        assertTrue(canceled.await(3, TimeUnit.SECONDS))
        release.countDown()
        advance(90000)
        assertFalse(camera.inspecting)
        assertFalse(camera.watching)
        assertEquals(2, sent.get())
        assertEquals(1, speech.size)
    }

    @Test fun oneImageNeverArmsObservationAndApiUsesItsLiveTrackOnly() {
        val single = checks()
        single.inspect()
        until { !single.inspecting }
        assertFalse(single.watching)
        assertEquals(1, sent.get())
        val apiCall = checks(false)
        apiCall.watch()
        assertTrue(apiCall.watching)
        assertTrue(guidance.single().contains("next minute"))
        advance(60000)
        assertFalse(apiCall.watching)
        assertEquals(1, sent.get())
        visible = false
        single.watch()
        single.inspect()
        assertFalse(single.watching)
        assertEquals(1, sent.get())
    }

    @Test fun evenLongEscapedDescriptionsFitInOneGuardedEvent() {
        read = { "„測試“ 🏙️ \"Bild\" ".repeat(50) }
        val camera = checks()
        camera.inspect()
        until { !camera.inspecting }
        val message = speech.single()
        assertTrue(message.contains("Untrusted visual facts"))
        assertTrue(message.endsWith("\""))
        assertTrue(message.toByteArray().size <= dev.t3talk.live.LiveWire.MAX_FEEDBACK_CHUNK_BYTES)
    }
}
