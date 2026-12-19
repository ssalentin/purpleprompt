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

    @Test fun frameDimensionsKeepTextAndFitTheServiceInBothOrientations() {
        assertEquals(1280 to 720, frameDimensions(1920, 1080))
        assertEquals(720 to 1280, frameDimensions(1080, 1920))
        assertEquals(1280 to 960, frameDimensions(4032, 3024))
        assertEquals(640 to 480, frameDimensions(640, 480))
        assertEquals(2 to 1280, frameDimensions(2, 2000))
    }

    @Test fun imageBudgetKeepsNormalFramesAndAveragesNoisyLumaAndChromaSeparately() {
        val source = ByteArray(24) { (it * 10).toByte() }
        var attempts = 0
        val large = ByteArray(512 * 1024 + 1)
        val small = boundedCameraJpeg(source, 4, 4) { pixels, width, height, _, out ->
            attempts++
            if (width == 4) out.write(large)
            else {
                assertEquals(2, width)
                assertEquals(2, height)
                assertArrayEquals(byteArrayOf(25, 45, 105, 125, 190.toByte(), 200.toByte()), pixels)
                out.write(42)
            }
            true
        }
        assertEquals(5, attempts)
        assertArrayEquals(byteArrayOf(42), small)
        val atLimit = boundedCameraJpeg(source, 4, 4) { pixels, _, _, quality, out ->
            assertSame(source, pixels)
            assertEquals(92, quality)
            out.write(large, 0, 512 * 1024)
            true
        }
        assertEquals(512 * 1024, atLimit.size)
    }

    @Test fun autoStartsSilentlyAndChangesStillWorkAfterOneMinute() {
        val camera = checks()
        advance(60000)
        assertEquals(0, sent.get())
        camera.begin(true)
        until { camera.status == SceneStatus.CURRENT }
        assertEquals(1, sent.get())
        assertTrue(guidance.last().contains("CAMERA FACTS"))
        assertTrue(guidance.last().contains("A test card"))
        source.color += 2
        advance(75000)
        assertEquals(1, source.images)
        assertTrue(source.frames > 60)
        source.color += 40
        advance(1000)
        assertEquals(SceneStatus.CHANGED, camera.status)
        assertTrue(guidance.last().contains("CAMERA PENDING"))
        read = { "A different card." }
        advance(500)
        until { camera.status == SceneStatus.CURRENT }
        assertEquals(2, sent.get())
        assertTrue(guidance.last().contains("A different card."))
        assertTrue(speech.isEmpty())
        assertTrue(camera.automatic)
        assertFalse(camera.watching)
        camera.stop()
        val count = source.frames
        advance(70000)
        assertEquals(count, source.frames)
    }

    @Test fun aChangedSceneWhileTheServerIsWorkingCannotBecomeCurrent() {
        val camera = checks()
        val release = CountDownLatch(1)
        read = { release.await(3, TimeUnit.SECONDS); "Discarded old view." }
        camera.begin(true)
        until { sent.get() == 1 }
        camera.question()
        source.color += 60
        release.countDown()
        until { camera.status == SceneStatus.CHANGED }
        assertFalse((guidance + speech).any { it.contains("Discarded old view.") })
        read = { "New view." }
        advance(500)
        until { camera.status == SceneStatus.CURRENT }
        assertEquals(2, sent.get())
        assertTrue(speech.single().contains("New view."))
        camera.question()
        advance(2000)
        assertEquals(2, sent.get())
    }

    @Test fun stopRevokesInFlightWorkAndLateResultsDoNotCrossLenses() {
        val camera = checks()
        val release = CountDownLatch(1)
        val canceled = CountDownLatch(1)
        read = { signal ->
            signal.setOnCancelListener { canceled.countDown() }
            release.await(3, TimeUnit.SECONDS)
            "Must be ignored."
        }
        camera.begin(true)
        until { sent.get() == 1 }
        camera.stop()
        assertTrue(canceled.await(3, TimeUnit.SECONDS))
        read = { "After switching." }
        camera.begin(true)
        release.countDown()
        until { camera.status == SceneStatus.CURRENT }
        advance(90000)
        assertEquals(2, sent.get())
        assertFalse((guidance + speech).any { it.contains("Must be ignored.") })
        assertTrue(guidance.last().contains("After switching."))
        camera.stop()
    }

    @Test fun manualModeNeverUploadsWithoutARequestAndApiUsesItsLiveTrackOnly() {
        val single = checks()
        single.begin(false)
        single.question()
        advance(70000)
        assertEquals(0, source.frames)
        single.inspect()
        until { !single.inspecting }
        assertFalse(single.watching)
        assertEquals(1, sent.get())
        source.color += 50
        advance(70000)
        assertEquals(1, sent.get())
        assertEquals(SceneStatus.CHANGED, single.status)
        val apiCall = checks(false)
        apiCall.begin(true)
        apiCall.watch()
        advance(75000)
        assertTrue(apiCall.watching)
        assertFalse(apiCall.automatic)
        assertTrue(guidance.last().contains("visible changes"))
        apiCall.endWatch()
        assertFalse(apiCall.watching)
        assertEquals(1, sent.get())
        visible = false
        single.watch()
        single.inspect()
        assertFalse(single.watching)
        assertEquals(1, sent.get())
    }

    @Test fun speechesAreOptionalAndStoppingThemLeavesAutomaticVisionAvailable() {
        val camera = checks()
        camera.begin(true)
        until { camera.status == SceneStatus.CURRENT }
        camera.watch()
        until { speech.size == 1 }
        advance(65000)
        source.color += 70
        advance(1400)
        until { speech.size == 2 }
        assertTrue(speech.last().contains("meaningful changes"))
        camera.endWatch()
        assertFalse(camera.watching)
        assertTrue(camera.automatic)
        source.color += 30
        advance(1500)
        until { camera.status == SceneStatus.CURRENT }
        assertEquals(2, speech.size)
        assertEquals(4, sent.get())
        assertTrue(guidance.last().contains("Silent update"))
    }

    @Test fun noFramesOrProviderFailureCannotConfirmASceneOrRunAnEndlessRetryLoop() {
        val camera = checks()
        source.noFrames = true
        camera.begin(true)
        advance(30000)
        assertEquals(2, source.frames)
        assertEquals(0, sent.get())
        assertEquals(SceneStatus.UNAVAILABLE, camera.status)
        assertTrue(guidance.last().contains("CAMERA UNAVAILABLE"))
        source.noFrames = false
        read = { error("Offline") }
        camera.question()
        until { camera.status == SceneStatus.UNAVAILABLE }
        assertTrue(speech.single().contains("UNAVAILABLE"))
        assertFalse(guidance.any { it.contains("CAMERA FACTS") })
        camera.stop()
        advance(60000)
        assertEquals(1, sent.get())
    }

    @Test fun rapidRestartsShareASlidingBudgetAndAnOldLensCannotResumeIt() {
        val camera = checks()
        repeat(6) {
            camera.begin(true)
            until { camera.status == SceneStatus.CURRENT }
            camera.stop()
        }
        camera.begin(true)
        assertEquals(SceneStatus.LIMITED, camera.status)
        assertEquals(6, sent.get())
        advance(59000)
        assertEquals(6, sent.get())
        advance(2000)
        until { camera.status == SceneStatus.CURRENT }
        assertEquals(7, sent.get())
        camera.stop()
        advance(85000)
        assertEquals(7, sent.get())
    }

    @Test fun significantLocalEditsAndColorChangesCountButNoiseDoesNot() {
        val reference = IntArray(3 * 1024) { 90 }
        val scene = IntArray(reference.size) { 95 }
        assertFalse(differentView(reference, scene))
        for (i in 0 until 36) scene[3 * i] = 220
        assertTrue(differentView(reference, scene))
        val color = IntArray(reference.size) { if (it % 3 == 2) 146 else 90 }
        assertTrue(differentView(reference, color))
    }

    @Test fun panningUsesOnlyLocalThumbnailsUntilANewSceneSettles() {
        val camera = checks()
        camera.begin(true)
        until { camera.status == SceneStatus.CURRENT }
        source.color = 125
        advance(900)
        assertEquals(SceneStatus.CHANGED, camera.status)
        repeat(150) { index ->
            source.color = if (index % 2 == 0) 30 else 125
            advance(450)
            assertEquals(SceneStatus.MOVING, camera.status)
        }
        assertEquals(1, source.images)
        assertTrue(guidance.last().contains("CAMERA PENDING"))
        read = { "The stable view." }
        advance(450)
        until { camera.status == SceneStatus.CURRENT }
        assertEquals(2, source.images)
        assertTrue(guidance.last().contains("The stable view"))
        camera.stop()
    }

    @Test fun smallHandMovementKeepsTheSameViewButMovingAnObjectRechecks() {
        val scene = IntArray(3 * 1024) { (it * 1117 + it / 7) % 256 }
        val shifted = IntArray(scene.size) { i ->
            val x = i / 3 % 32
            scene[if (x == 0) i else i - 3]
        }
        assertFalse(differentView(scene, shifted))
        for (row in 8..19) for (col in 8..19) shifted[3 * (row * 32 + col)] = 0
        assertTrue(differentView(scene, shifted))
    }

    @Test fun aQuestionBetweenPollsRefreshesTheChangedViewWithoutAButton() {
        val camera = checks()
        camera.begin(true)
        until { camera.status == SceneStatus.CURRENT }
        camera.question()
        assertEquals(1, sent.get())
        source.color += 70
        camera.question()
        assertEquals(SceneStatus.CHANGED, camera.status)
        read = { "The second scene." }
        advance(500)
        until { camera.status == SceneStatus.CURRENT }
        assertTrue(speech.single().contains("The second scene."))
        assertEquals(2, sent.get())
        camera.stop()
    }

    @Test fun providerOutageDoesNotContinuouslyUploadTheSameFrameAndANewViewRecovers() {
        val camera = checks()
        read = { error("Unavailable") }
        camera.begin(true)
        until { camera.status == SceneStatus.UNAVAILABLE }
        advance(6100)
        until { camera.status == SceneStatus.UNAVAILABLE }
        advance(90000)
        assertEquals(2, sent.get())
        read = { "The new card." }
        source.color += 50
        advance(2100)
        until { camera.status == SceneStatus.CURRENT }
        assertEquals(3, sent.get())
        assertTrue(guidance.last().contains("The new card"))
        camera.stop()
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
