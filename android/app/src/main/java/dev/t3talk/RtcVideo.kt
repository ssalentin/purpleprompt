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
import org.webrtc.RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.Executor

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
    fun frame(receive: (CameraStill?) -> Unit)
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
    private var capture: Capture? = null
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
            surface.setEnableHardwareScaler(true)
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

    override fun frame(receive: (CameraStill?) -> Unit) {
        val token = generation
        engine.execute {
            if (generation == token) capture?.frame = receive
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
        @Volatile var frame: ((CameraStill?) -> Unit)? = null
        private var capturer: CameraVideoCapturer? = null
        private var helper: SurfaceTextureHelper? = null
        private var source: VideoSource? = null
        private var track: VideoTrack? = null
        @Volatile private var closed = false
        private val valid get() = !closed && token == generation

        fun open(lens: Lens, preview: VideoSink) {
            check(available && app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            val cameras: CameraEnumerator = if (Camera2Enumerator.isSupported(app)) Camera2Enumerator(app)
                else Camera1Enumerator(true)
            val name = cameras.deviceNames.first { if (lens == Lens.FRONT) cameras.isFrontFacing(it) else cameras.isBackFacing(it) }
            val maker = checkNotNull(factory)
            val device = checkNotNull(cameras.createCapturer(name, this)).also { capturer = it }
            val texture = checkNotNull(SurfaceTextureHelper.create("PurplePromptCamera", context)).also { helper = it }
            val input = maker.createVideoSource(false).also { source = it }
            val width = if (softwareAvc) 640 else 960
            val height = if (softwareAvc) 480 else 540
            input.adaptOutputFormat(width, height, 12)
            val observer = input.capturerObserver
            device.initialize(texture, app, object : CapturerObserver {
                override fun onCapturerStarted(success: Boolean) {
                    if (valid) observer.onCapturerStarted(success)
                    if (!success) fail()
                }
                override fun onCapturerStopped() {
                    if (valid) fail()
                }
                override fun onFrameCaptured(frame: VideoFrame) {
                    if (valid) observer.onFrameCaptured(frame)
                }
            })
            if (!valid) return
            val outgoing = maker.createVideoTrack("camera-$token", input).also { track = it }
            outgoing.addSink { sample ->
                if (!valid) return@addSink
                preview.onFrame(sample)
                val receiver = frame ?: return@addSink
                frame = null
                val jpeg = runCatching { cameraJpeg(sample) }.getOrNull()
                main.post { if (valid) receiver(jpeg) }
            }
            check(checkNotNull(video).sender.setTrack(outgoing, false))
            if (valid) device.startCapture(width, height, 15)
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
                            .joinToString(" ") { it + "=" + count(it) }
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
            frame = null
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
