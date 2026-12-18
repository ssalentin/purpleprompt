package dev.t3talk

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.os.SystemClock
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.Logging
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtcCertificatePem
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.Executors

internal interface VoicePeer {
    val startMethod: CallStart get() = CallStart.STANDARD
    val video: CameraPort? get() = null
    fun connect()
    fun answer(sdp: String)
    fun send(text: String)
    fun primeMicrophone() = Unit
    fun microphone(enabled: Boolean)
    fun playout(enabled: Boolean) = Unit
    fun gain(multiplier: Double) = Unit
    fun shutdown(closeFrame: String?)
}

internal interface VoiceListener {
    fun offer(sdp: String, prepared: Answer? = null)
    fun event(payload: String)
    fun network(connected: Boolean)
    fun videoReady() = Unit
    fun capturing()
    fun level(value: Float)
    fun playback(value: Float)
    fun failed(message: String)
}

/** A sole WebRTC peer. Only the data channel carries text. No recording or audio files. */
internal class RtcPeer private constructor(context: Context) : StandbyPeer {
    private var listener: VoiceListener? = null
    override var startMethod = CallStart.STANDARD
        private set
    private var offerReady: ((String?) -> Unit)? = null
    private var prepared: CallStandby.Ready<RtcPeer>? = null
    private var gathering = false
    private var audioSender: RtpSender? = null
    private var certificate: RtcCertificatePem? = null
    private var localSet = false
    private var remote: String? = null
    private val app = context.applicationContext
    override val video = RtcVideo(app, engine)
    @Volatile private var closed = false
    private var pc: PeerConnection? = null
    private var channel: DataChannel? = null
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var source: AudioSource? = null
    private var mic: AudioTrack? = null
    // Owned and disposed by PeerConnection. Do not retain tracks from onTrack callbacks.
    private var incoming: AudioTrack? = null
    private var clientRecording = false
    private val gate = CaptureGate(
        first = { ui { capturing() } },
        meter = { bytes -> capture.push(bytes, SystemClock.elapsedRealtime())?.let { value -> ui { level(value) } } },
        failure = { ui { failed("Die Aufnahme konnte nicht vollständig übertragen werden. Bitte erneut starten.") } },
    )
    private var receiveGain = 1.0
    private val capture = VoiceEnergy()
    private val output = VoiceEnergy()
    val testToneRms get() = output.testRms

    private fun ui(action: VoiceListener.() -> Unit) {
        main.post { if (!closed) listener?.action() }
    }

    private fun failure(message: String) {
        main.post {
            if (!closed) offerReady?.invoke(null) ?: listener?.failed(message)
        }
    }

    private fun rtc(action: () -> Unit) {
        if (closed) return
        engine.execute {
            if (closed) return@execute
            try {
                action()
            } catch (_: Exception) {
                failure("Die Sprachverbindung konnte nicht hergestellt werden.")
            } catch (_: LinkageError) {
                failure("Die WebRTC-Bibliothek ist auf diesem Gerät nicht verfügbar.")
            }
        }
    }

    private fun prepare() {
        if (factory != null) return
        initialize(app)
        val module = JavaAudioDeviceModule.builder(app)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setEnableVolumeLogger(false)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String) = audioError()
                override fun onWebRtcAudioRecordStartError(errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode, errorMessage: String) = audioError()
                override fun onWebRtcAudioRecordError(errorMessage: String) = audioError()
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(errorMessage: String) = audioError()
                override fun onWebRtcAudioTrackStartError(errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode, errorMessage: String) = audioError()
                override fun onWebRtcAudioTrackError(errorMessage: String) = audioError()
            })
            .setAudioBufferCallback { buffer, encoding, channels, _, bytes, timestamp ->
                gate.process(buffer, bytes, encoding == android.media.AudioFormat.ENCODING_PCM_16BIT && channels == 1)
                timestamp
            }
            .setPlaybackSamplesReadyCallback { samples ->
                output.push(samples.data, SystemClock.elapsedRealtime())?.let { value -> ui { playback(value) } }
            }
            .createAudioDeviceModule()
        adm = module
        module.setMicrophoneMute(true)
        try {
            factory = PeerConnectionFactory.builder().setAudioDeviceModule(module)
                .also(video::configure).createPeerConnectionFactory()
        } finally {
            if (factory == null) {
                adm = null
                module.release()
            }
        }
        certificate = runCatching { RtcCertificatePem.generateCertificate() }.getOrNull()
    }

    override fun prepareOffer(video: Boolean, gather: Boolean, done: (String?) -> Unit) {
        offerReady = done
        this.video.requested = video
        rtc { buildOffer(standby = true, gather = gather) }
    }

    override fun connect() {
        val ready = prepared
        prepared = null
        rtc {
            if (ready != null) {
                val peer = checkNotNull(pc)
                attachMicrophone(checkNotNull(factory), peer)
                peer.setAudioPlayout(true)
                peer.setAudioRecording(true)
                ui { offer(ready.sdp, ready.answer) }
            } else {
                VoiceTiming.mark("native")
                initialize(app)
                VoiceTiming.mark("library")
                buildOffer(standby = false, gather = false)
            }
        }
    }

    private fun attachMicrophone(f: PeerConnectionFactory, peer: PeerConnection) {
        val audio = f.createAudioSource(MediaConstraints())
        source = audio
        val track = f.createAudioTrack("talk-mic", audio)
        mic = track
        track.setEnabled(false)
        val sender = audioSender
        if (sender != null) check(sender.setTrack(track, false))
        else peer.addTrack(track, listOf("t3talk"))
    }

    private fun buildOffer(standby: Boolean, gather: Boolean) {
        prepare()
        val f = checkNotNull(factory)
        if (!standby) VoiceTiming.mark("factory")
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            certificate = this@RtcPeer.certificate
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = if (gather) PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
                else PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val peer = checkNotNull(f.createPeerConnection(config, peerEvents))
        pc = peer
        if (standby) {
            peer.setAudioRecording(false)
            peer.setAudioPlayout(false)
            val init = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("t3talk"))
            audioSender = checkNotNull(peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, init)).sender
        } else attachMicrophone(f, peer)
        video.offer(f, peer)
        channel = peer.createDataChannel("oai-events", DataChannel.Init()).also { it.registerObserver(dataEvents) }
        peer.createOffer(object : Signals() {
            override fun onCreateSuccess(description: SessionDescription) = rtc {
                // The ordinary call overlaps local negotiation with HTTPS signalling.
                if (!standby) ui { offer(description.description) }
                peer.setLocalDescription(object : Signals() {
                    override fun onSetSuccess() = rtc {
                        localSet = true
                        if (gather) {
                            gathering = true
                            gathered()
                        } else if (standby) publish(description.description)
                        remote?.let(::applyAnswer)
                        remote = null
                    }
                }, description)
            }
        }, MediaConstraints())
    }

    private fun gathered() {
        val peer = pc ?: return
        if (!gathering || peer.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) return
        gathering = false
        publish(checkNotNull(peer.localDescription).description)
    }

    private fun publish(sdp: String) {
        main.post { if (!closed) offerReady?.invoke(sdp) }
    }

    private fun audioError() = failure("Mikrofon oder Audioausgabe ist gerade nicht verfügbar.")

    override fun answer(sdp: String) = rtc {
        if (localSet) applyAnswer(sdp) else remote = sdp
    }

    private fun applyAnswer(sdp: String) {
        pc?.setRemoteDescription(object : Signals() {
            override fun onSetSuccess() = rtc {
                // In Unified Plan, read receivers only after SDP has been applied. Calling
                // getReceivers() again would dispose the wrappers returned by the first call.
                incoming = pc?.receivers?.firstNotNullOfOrNull { it.track() as? AudioTrack }
                incoming?.setVolume(receiveGain)
                video.negotiated()
                if (video.available) ui { videoReady() }
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    override fun gain(multiplier: Double) = rtc {
        receiveGain = multiplier
        incoming?.setVolume(receiveGain)
    }

    override fun primeMicrophone() {
        if (closed) return
        gate.prime()
        rtc {
            val module = adm ?: return@rtc
            if (!clientRecording) {
                // A disabled sender stops native recording in WebRTC M150. Keep the sender
                // clock running with silence until session.started, even during DTLS setup.
                module.setMicrophoneMute(false)
                mic?.setEnabled(true)
                clientRecording = true
                if (!module.requestStartRecording()) audioError()
            }
        }
    }

    override fun microphone(enabled: Boolean) {
        if (closed) return
        if (enabled) gate.live() else gate.discard()
        rtc {
            adm?.setMicrophoneMute(!enabled)
            mic?.setEnabled(enabled)
            releaseRecording()
        }
    }

    private fun releaseRecording() {
        if (clientRecording) {
            clientRecording = false
            adm?.requestStopRecording()
        }
    }

    override fun playout(enabled: Boolean) = rtc {
        // Keep the receiver synchronized during brief navigation instructions.
        adm?.setSpeakerMute(!enabled)
    }

    private fun transmit(text: String): Boolean {
        val data = channel ?: return false
        if (data.state() != DataChannel.State.OPEN || data.bufferedAmount() > 262144) return false
        return data.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false))
    }

    override fun send(text: String) = rtc {
        if (!transmit(text)) ui { failed("Der Sprachkanal wurde getrennt.") }
    }

    override fun shutdown(closeFrame: String?) {
        if (closed) return
        closed = true
        offerReady = null
        prepared = null
        video.stop()
        listener = null
        gate.discard()
        engine.execute {
            gate.discard()
            runCatching { releaseRecording() }
            runCatching { adm?.setMicrophoneMute(true) }
            runCatching { mic?.setEnabled(false) }
            runCatching { pc?.setAudioRecording(false) }
            runCatching { pc?.setAudioPlayout(false) }
            val closing = closeFrame != null && runCatching { transmit(closeFrame) }.getOrDefault(false)
            if (closing) main.postDelayed({ dispose() }, 1750) else dispose()
        }
    }

    // Never call dispose() from a libwebrtc callback. It may synchronously join that thread.
    private fun dispose() {
        engine.execute {
            if (disposed) return@execute
            disposed = true
            runCatching { channel?.unregisterObserver() }
            runCatching { channel?.close() }
            runCatching { channel?.dispose() }
            incoming = null
            audioSender = null
            remote = null
            certificate = null
            runCatching { pc?.dispose() }
            runCatching { mic?.dispose() }
            runCatching { source?.dispose() }
            runCatching { factory?.dispose() }
            video.release()
            runCatching { adm?.release() }
            channel = null
            pc = null
            mic = null
            source = null
            factory = null
            adm = null
        }
    }
    private var disposed = false

    private open inner class Signals : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(reason: String) = failure("Das Audioangebot konnte nicht erstellt werden.")
        override fun onSetFailure(reason: String) = failure("Die Audioverbindung wurde abgelehnt.")
    }

    private val dataEvents = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit
        override fun onStateChange() = rtc {
            if (channel?.state() == DataChannel.State.CLOSED) failure("Das Gespräch wurde beendet.")
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary || buffer.data.remaining() > 256 * 1024) return
            val data = ByteArray(buffer.data.remaining())
            buffer.data.get(data)
            val payload = String(data, Charsets.UTF_8)
            if (closed) {
                if (payload.contains("session.closed")) dispose()
            } else ui { event(payload) }
        }
    }

    private val peerEvents = object : PeerConnection.Observer {
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            when (state) {
                PeerConnection.PeerConnectionState.FAILED -> failure("Sprachverbindung unterbrochen.")
                PeerConnection.PeerConnectionState.DISCONNECTED -> ui { network(false) }
                PeerConnection.PeerConnectionState.CONNECTED -> ui { network(true) }
                else -> Unit
            }
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) rtc { gathered() }
        }
        override fun onIceCandidate(candidate: IceCandidate) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    companion object {
        private val engine = Executors.newSingleThreadExecutor()
        private var initialized = false

        // The lightweight staged factory can be used by a foreground preparation or by
        // a cold start (assistant, immediately tapping Start, or an older gateway).
        private var staged: RtcPeer? = null
        private val standby = CallStandby<RtcPeer>()

        fun warm(context: Context, factory: Boolean = false) {
            if (staged != null || standby.occupied) return
            val app = context.applicationContext
            if (!factory) {
                engine.execute { runCatching { initialize(app) } }
                return
            }
            val idle = RtcPeer(app)
            staged = idle
            engine.execute { if (!idle.closed) runCatching { idle.prepare() } }
            main.postDelayed({
                if (staged === idle) {
                    staged = null
                    idle.shutdown(null)
                }
            }, 120_000L)
        }

        private fun fresh(context: Context): RtcPeer = (staged ?: RtcPeer(context)).also { staged = null }

        fun preconnect(context: Context) {
            standby.stage(CallPlan.current(context)) { fresh(context) }
        }

        fun cancelStandby() = standby.clear()

        fun take(context: Context, listener: VoiceListener): RtcPeer {
            val ready = standby.take(CallPlan.current(context))
            val peer = ready?.peer ?: fresh(context)
            peer.offerReady = null
            peer.prepared = ready
            if (ready != null) {
                peer.startMethod = if (ready.answer != null) CallStart.INSTANT else CallStart.LOCAL
                VoiceTiming.mark(if (ready.answer != null) "instant" else "localOffer")
            }
            peer.listener = listener
            return peer
        }

        private fun initialize(app: Context) {
            if (!initialized) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
                    .setEnableInternalTracer(false)
                    .setInjectableLogger({ _, _, _ -> }, Logging.Severity.LS_NONE)
                    .createInitializationOptions())
                initialized = true
            }
        }
    }
}
