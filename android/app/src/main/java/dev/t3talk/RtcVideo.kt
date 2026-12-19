package dev.t3talk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEncoderFactory
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.CapturerObserver
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.RearCameraCapturer
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

internal enum class Lens { FRONT, BACK }

internal class CameraPreview(
    val view: android.view.View, val sink: VideoSink, val release: () -> Unit,
    val afterRender: (() -> Unit) -> Unit = { it() },
)

internal interface CameraPort {
    var requested: Boolean
    val available: Boolean
    val lenses: Set<Lens>
    fun preview(context: Context, lens: Lens): CameraPreview
    fun start(lens: Lens, preview: VideoSink, state: (Boolean) -> Unit)
    val hasTorch: Boolean
    fun torch(enabled: Boolean, done: (Boolean) -> Unit)
    fun frame(includeImage: Boolean, receive: (CameraStill?) -> Unit)
    fun stop()
}

/**
 * The factory and send-only transceiver can exist before camera permission.
 * The actual capturer lives only between start and stop. All WebRTC mutations
 * run on the peer executor. Revoking a generation also gates frames immediately
 * on the capture thread, even while native shutdown or camera opening is queued.
 */
internal class RtcVideo(private val app: Context, private val engine: Executor) : CameraPort {
    override val lenses = buildSet {
        val hardware = app.packageManager
        if (hardware.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) add(Lens.FRONT)
        if (hardware.hasSystemFeature(PackageManager.FEATURE_CAMERA)) add(Lens.BACK)
    }
    @Volatile override var requested = false
    @Volatile override var available = false
        private set
    private val context get() = egl?.eglBaseContext
    private var egl: EglBase? = null
    private var softwareAvc = false
    @Volatile var testCounters = ""
        private set
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var video: RtpTransceiver? = null
    @Volatile private var capture: Capture? = null
    @Volatile private var generation = 0L // Written on the main looper.

    fun configure(builder: PeerConnectionFactory.Builder) {
        if (lenses.isEmpty()) return
        runCatching {
            val root = EglBase.create()
            egl = root
            val encoder = CameraEncoderFactory(root.eglBaseContext)
            softwareAvc = encoder.softwareAvc
            val decoder = DefaultVideoDecoderFactory(root.eglBaseContext)
            builder.setVideoEncoderFactory(encoder).setVideoDecoderFactory(decoder)
        }.onFailure { release() }
    }

    fun offer(factory: PeerConnectionFactory, peer: PeerConnection) {
        if (!requested || egl == null) return
        // Audio-only on phones without AVC. Never prompt for permission here.
        runCatching {
            val codecs = factory.getRtpSenderCapabilities(MEDIA_TYPE_VIDEO).codecs
            if (codecs.none { it.name.equals("H264", ignoreCase = true) }) return
            this.factory = factory
            pc = peer
            video = peer.addTransceiver(MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(SEND_ONLY))
            video?.setCodecPreferences(codecs.filter {
                it.name.equals("H264", ignoreCase = true) || it.name.equals("rtx", ignoreCase = true)
            })
        }
    }

    fun negotiated() {
        available = runCatching { video?.currentDirection == SEND_ONLY }.getOrDefault(false)
    }

    override fun preview(context: Context, lens: Lens): CameraPreview {
        val surface = SurfaceViewRenderer(context)
        try {
            surface.setSecure(true)
            surface.init(checkNotNull(this.context), null)
            surface.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            surface.setEnableHardwareScaler(false)
            surface.setMirror(lens == Lens.FRONT)
            return CameraPreview(surface, surface, surface::release) { ready ->
                // A zero-size listener fires after the EGL swap without reading back a bitmap.
                surface.addFrameListener({ main.post { ready() } }, 0f)
            }
        } catch (e: Throwable) {
            runCatching { surface.release() }
            throw e
        }
    }

    override fun start(lens: Lens, preview: VideoSink, state: (Boolean) -> Unit) {
        val token = ++generation
        engine.execute {
            closeCapture()
            if (generation != token) return@execute
            val next = Capture(token, state)
            capture = next
            runCatching { next.open(lens, preview) }.onFailure { next.fail() }
        }
    }

    override val hasTorch get() = capture?.rear?.hasTorch() == true
    override fun torch(enabled: Boolean, done: (Boolean) -> Unit) {
        val token = generation
        val rear = capture?.rear ?: return done(false)
        rear.torch(enabled, { token == generation }) { applied ->
            main.post { if (token == generation) done(applied) }
        }
    }

    private class Sample(val image: Boolean, val receive: (CameraStill?) -> Unit)
    override fun frame(includeImage: Boolean, receive: (CameraStill?) -> Unit) {
        val token = generation
        engine.execute {
            if (generation == token) capture?.frame?.set(Sample(includeImage, receive))
        }
    }

    override fun stop() {
        generation++
        engine.execute(::closeCapture)
    }

    private fun closeCapture() {
        val current = capture ?: return
        capture = null
        current.close()
    }

    fun release() {
        available = false
        closeCapture()
        video = null
        pc = null
        factory = null
        runCatching { egl?.release() }
        egl = null
    }

    private inner class Capture(private val token: Long, private val state: (Boolean) -> Unit) :
        CameraVideoCapturer.CameraEventsHandler {
        val frame = AtomicReference<Sample?>()
        @Volatile var rear: RearCameraCapturer? = null
            private set
        private var capturer: CameraVideoCapturer? = null
        private var helper: SurfaceTextureHelper? = null
        private var source: VideoSource? = null
        private var track: VideoTrack? = null
        @Volatile private var closed = false
        @Volatile private var captureSize = ""
        private val valid get() = !closed && token == generation

        fun open(lens: Lens, preview: VideoSink) {
            check(available && app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            val cameras: CameraEnumerator = if (Camera2Enumerator.isSupported(app)) Camera2Enumerator(app)
                else Camera1Enumerator(true)
            val name = cameras.deviceNames.first { if (lens == Lens.FRONT) cameras.isFrontFacing(it) else cameras.isBackFacing(it) }
            val maker = checkNotNull(factory)
            val device = if (lens == Lens.BACK && cameras is Camera2Enumerator)
                RearCameraCapturer(app, name, this).also { rear = it }
            else checkNotNull(cameras.createCapturer(name, this))
            capturer = device
            val texture = checkNotNull(SurfaceTextureHelper.create("PurplePromptCamera", context)).also { helper = it }
            val input = maker.createVideoSource(false).also { source = it }
            // Capture and preview at the sensor's detail level. Only the uplink is adapted.
            val supported = runCatching { cameras.getSupportedFormats(name) }.getOrNull().orEmpty()
            val fullHd = supported.any { it.width == 1920 && it.height == 1080 &&
                (it.framerate.max <= 0 || it.framerate.max >= 24000) }
            val fps = if (softwareAvc) 15 else 24
            if (softwareAvc) input.adaptOutputFormat(960, 540, fps)
            else input.adaptOutputFormat(1280, 720, fps)
            val observer = input.capturerObserver
            device.initialize(texture, app, object : CapturerObserver {
                override fun onCapturerStarted(success: Boolean) {
                    // WebRTC reports false for each attempt, including a rejected custom
                    // session before the stock Camera2 fallback. Its final error or our
                    // start deadline is responsible for closing a failed capture.
                    if (valid) observer.onCapturerStarted(success)
                }
                override fun onCapturerStopped() {
                    if (valid) fail()
                }
                override fun onFrameCaptured(frame: VideoFrame) {
                    if (!valid) return
                    if (BuildConfig.TEST_TONE && captureSize.isEmpty())
                        captureSize = "capture=" + frame.buffer.width + "x" + frame.buffer.height
                    preview.onFrame(frame)
                    if (!valid) return
                    observer.onFrameCaptured(frame)
                    val request = this@Capture.frame.getAndSet(null) ?: return
                    if (!valid) return
                    val sample = runCatching { cameraSample(frame, request.image) }.getOrNull()
                    if (sample == null || !request.image) {
                        main.post { if (valid) request.receive(sample?.let { CameraStill(null, it.colors) }) }
                    } else async({ if (valid) sample.encode() else null }) { result ->
                        if (valid) request.receive(result.getOrNull())
                    }
                }
            })
            if (!valid) return
            val outgoing = maker.createVideoTrack("camera-$token", input).also { track = it }
            val sender = checkNotNull(video).sender
            check(sender.setTrack(outgoing, false))
            // Let WebRTC reduce the frame rate before dropping fine detail. Never force
            // a minimum bandwidth at the expense of the voice connection.
            runCatching {
                val parameters = sender.parameters
                parameters.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                for (encoding in parameters.encodings) {
                    encoding.maxFramerate = fps
                    encoding.maxBitrateBps = if (softwareAvc) 1_500_000 else 3_000_000
                }
                sender.setParameters(parameters)
            }
            if (valid) device.startCapture(if (fullHd) 1920 else 1280, if (fullHd) 1080 else 720, 30)
        }

        // A preview alone cannot establish that the encoder is sending video.
        override fun onFirstFrameAvailable() = checkStats(null, 0)
        private var live = false
        private fun checkStats(previous: Long?, stalled: Int) {
            engine.execute {
                if (!valid) return@execute
                runCatching {
                    checkNotNull(pc).getStats(checkNotNull(video).sender) { report ->
                        if (!valid) return@getStats
                        val stats = report.statsMap.values.filter {
                            it.type == "outbound-rtp" && it.members["kind"] == "video"
                        }
                        fun count(name: String) = stats.sumOf { (it.members[name] as? Number)?.toLong() ?: 0L }
                        val frames = count("framesSent")
                        if (BuildConfig.TEST_TONE) testCounters = listOf("framesEncoded", "framesSent", "keyFramesEncoded",
                            "packetsSent", "bytesSent", "nackCount", "pliCount", "frameWidth", "frameHeight")
                            .joinToString(" ") { it + "=" + count(it) } +
                            " $captureSize rearSession=" + (rear?.hasSession() == true) + " torch=" + hasTorch
                        main.post {
                            if (!valid) return@post
                            val moving = previous != null && frames > previous && count("bytesSent") > 0L
                            if (!live && moving && frames >= 2) {
                                live = true
                                state(true)
                            }
                            if (live && !moving && stalled >= 3) return@post fail()
                            main.postDelayed({
                                if (valid) checkStats(frames, if (moving) 0 else stalled + 1)
                            }, if (live) 2000L else 300L)
                        }
                    }
                }.onFailure { fail() }
            }
        }

        fun fail() {
            if (valid) main.post { if (valid) state(false) }
        }
        override fun onCameraError(errorDescription: String) = fail()
        override fun onCameraDisconnected() = fail()
        override fun onCameraFreezed(errorDescription: String) = fail()
        override fun onCameraOpening(cameraName: String) = Unit
        override fun onCameraClosed() = fail()

        fun close() {
            closed = true
            frame.set(null)
            rear = null
            runCatching { track?.setEnabled(false) }
            runCatching { video?.sender?.setTrack(null, false) }
            runCatching { capturer?.stopCapture() }
            runCatching { capturer?.dispose() }
            runCatching { track?.dispose() }
            runCatching { source?.dispose() }
            runCatching { helper?.dispose() }
        }
    }
}
