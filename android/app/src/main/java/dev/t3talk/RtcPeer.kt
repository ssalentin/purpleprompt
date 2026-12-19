package dev.t3talk

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.os.SystemClock
import dev.t3talk.live.ActivatablePeer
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
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.Executors

internal interface VoicePeer {
    val video: CameraPort? get() = null
    fun connect()
    fun answer(sdp: String)
    fun send(text: String)
    fun primeMicrophone() = Unit
    fun microphone(enabled: Boolean)
    fun playout(enabled: Boolean) = Unit
    fun gain(multiplier: Double) = Unit
    fun shutdown(closeFrame: String?, onFinalEvent: ((String) -> Unit)? = null)
}

internal interface VoiceListener {
    fun offer(sdp: String)
    fun event(payload: String)
    fun network(connected: Boolean)
    fun videoReady() = Unit
    fun capturing()
    fun level(value: Float)
    fun playback(value: Float)
    fun failed(message: String)
}

/** A sole WebRTC peer. Only the data channel carries text. No recording or audio files. */
internal class RtcPeer private constructor(context: Context) : VoicePeer, ActivatablePeer {
    private var listener: VoiceListener? = null
    private var certificate: RtcCertificatePem? = null
    private var localSet = false
    private var remote: String? = null
    private var audioTransceiver: RtpTransceiver? = null
    private var finalEventCallback: ((String) -> Unit)? = null
    private var instantActivated = false
    private val app = context.applicationContext
    override val video = RtcVideo(app, engine)
    @Volatile private var closed = false
    var preNegotiatedDcid: Int? = null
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

    private fun rtc(action: () -> Unit) {
        if (closed) return
        engine.execute {
            if (closed) return@execute
            try {
                action()
            } catch (_: Exception) {
                ui { failed("Die Sprachverbindung konnte nicht hergestellt werden.") }
            } catch (_: LinkageError) {
                ui { failed("Die WebRTC-Bibliothek ist auf diesem Gerät nicht verfügbar.") }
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

    override fun connect() = rtc {
        if (instantActivated) return@rtc
        VoiceTiming.mark("native")
        initialize(app)
        VoiceTiming.mark("library")
        prepare()
        val f = checkNotNull(factory)
        VoiceTiming.mark("factory")
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            certificate = this@RtcPeer.certificate
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val peer = checkNotNull(f.createPeerConnection(config, peerEvents))
        pc = peer
        val audio = f.createAudioSource(MediaConstraints())
        source = audio
        val track = f.createAudioTrack("talk-mic", audio)
        mic = track
        track.setEnabled(false)
        peer.addTrack(track, listOf("t3talk"))
        video.offer(f, peer)
        channel = createDataChannel(peer)
        peer.createOffer(object : Signals() {
            override fun onCreateSuccess(description: SessionDescription) = rtc {
                // Send the original offer immediately, just as before gathering ICE. Applying
                // the local description and HTTPS signalling can run concurrently.
                ui { offer(description.description) }
                peer.setLocalDescription(object : Signals() {
                    override fun onSetSuccess() = rtc {
                        localSet = true
                        remote?.let(::applyAnswer)
                        remote = null
                    }
                }, description)
            }
        }, MediaConstraints())
    }

    private fun createDataChannel(peer: PeerConnection): DataChannel {
        val init = DataChannel.Init().apply {
            val dcid = preNegotiatedDcid
            if (dcid != null && dcid in 0..65534) {
                negotiated = true
                id = dcid
            }
        }
        return peer.createDataChannel("oai-events", init).also { it.registerObserver(dataEvents) }
    }

    private var instantOfferDelivered = false
    private var instantOfferCallback: ((String) -> Unit)? = null
    private var instantErrorCallback: ((String) -> Unit)? = null

    /**
     * Prepare a PeerConnection for Instant Connect without creating an AudioSource/AudioTrack
     * or opening the microphone or camera.
     */
    override fun prepareOffer(
        videoRequested: Boolean,
        dcid: Int?,
        onOffer: (String) -> Unit,
        onError: (String) -> Unit,
    ) = rtc {
        preNegotiatedDcid = dcid
        instantOfferDelivered = false
        instantOfferCallback = onOffer
        instantErrorCallback = onError
        initialize(app)
        prepare()
        val f = checkNotNull(factory)
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            certificate = this@RtcPeer.certificate
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val peer = checkNotNull(f.createPeerConnection(config, peerEvents))
        pc = peer
        audioTransceiver = peer.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV),
        )
        video.requested = videoRequested
        video.offer(f, peer)
        channel = createDataChannel(peer)
        peer.createOffer(object : Signals() {
            override fun onCreateSuccess(description: SessionDescription) = rtc {
                peer.setLocalDescription(object : Signals() {
                    override fun onSetSuccess() = rtc {
                        localSet = true
                        // Wait briefly for ICE candidates so the prepared ticket activates cleanly.
                        main.postDelayed({ deliverInstantOffer() }, 1500L)
                        if (peer.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
                            deliverInstantOffer()
                        }
                    }
                    override fun onSetFailure(reason: String) = failInstant("Die Audioverbindung konnte nicht vorbereitet werden.")
                }, description)
            }
            override fun onCreateFailure(reason: String) = failInstant("Das Audioangebot konnte nicht erstellt werden.")
        }, MediaConstraints())
    }

    private fun deliverInstantOffer() {
        if (closed || instantOfferDelivered) return
        val sdp = pc?.localDescription?.description ?: return
        instantOfferDelivered = true
        val cb = instantOfferCallback
        instantOfferCallback = null
        instantErrorCallback = null
        if (cb != null) main.post { if (!closed) cb(sdp) }
    }

    private fun failInstant(message: String) {
        if (closed || instantOfferDelivered) return
        instantOfferDelivered = true
        val cb = instantErrorCallback
        instantOfferCallback = null
        instantErrorCallback = null
        if (cb != null) main.post { if (!closed) cb(message) }
    }

    override fun activate(listener: VoiceListener, answerSdp: String) {
        this.listener = listener
        instantActivated = true
        rtc {
            val f = factory ?: return@rtc ui { failed("Die vorbereitete Verbindung ist nicht mehr aktiv.") }
            val audio = f.createAudioSource(MediaConstraints())
            source = audio
            val track = f.createAudioTrack("talk-mic", audio)
            mic = track
            track.setEnabled(false)
            val tx = audioTransceiver ?: return@rtc ui { failed("Der Audiokanal fehlt.") }
            tx.sender.setTrack(track, false)
            if (localSet) applyAnswer(answerSdp) else remote = answerSdp
        }
    }

    override fun discard() {
        shutdown(null, null)
    }

    private fun audioError() = ui { failed("Mikrofon oder Audioausgabe ist gerade nicht verfügbar.") }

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

    override fun shutdown(closeFrame: String?, onFinalEvent: ((String) -> Unit)?) {
        if (closed) return
        closed = true
        video.stop()
        listener = null
        finalEventCallback = onFinalEvent
        instantOfferCallback = null
        instantErrorCallback = null
        gate.discard()
        engine.execute {
            gate.discard()
            runCatching { releaseRecording() }
            runCatching { adm?.setMicrophoneMute(true) }
            runCatching { mic?.setEnabled(false) }
            runCatching { pc?.setAudioRecording(false) }
            runCatching { pc?.setAudioPlayout(false) }
            val closing = closeFrame != null && runCatching { transmit(closeFrame) }.getOrDefault(false)
            if (closing) main.postDelayed({ dispose() }, 2500) else dispose()
        }
    }

    // Never call dispose() from a libwebrtc callback. It may synchronously join that thread.
    private fun dispose() {
        engine.execute {
            if (disposed) return@execute
            disposed = true
            finalEventCallback = null
            runCatching { channel?.unregisterObserver() }
            runCatching { channel?.close() }
            runCatching { channel?.dispose() }
            incoming = null
            audioTransceiver = null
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
        override fun onCreateFailure(reason: String) = ui { failed("Das Audioangebot konnte nicht erstellt werden.") }
        override fun onSetFailure(reason: String) = ui { failed("Die Audioverbindung wurde abgelehnt.") }
    }

    private val dataEvents = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit
        override fun onStateChange() = rtc {
            if (channel?.state() == DataChannel.State.CLOSED) ui { failed("Das Gespräch wurde beendet.") }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary || buffer.data.remaining() > 256 * 1024) return
            val data = ByteArray(buffer.data.remaining())
            buffer.data.get(data)
            val payload = String(data, Charsets.UTF_8)
            if (closed) {
                if (payload.contains("session.closed")) {
                    val cb = finalEventCallback
                    finalEventCallback = null
                    if (cb != null) main.post { cb(payload) }
                    dispose()
                }
            } else ui { event(payload) }
        }
    }

    private val peerEvents = object : PeerConnection.Observer {
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            when (state) {
                PeerConnection.PeerConnectionState.FAILED -> ui { failed("Sprachverbindung unterbrochen.") }
                PeerConnection.PeerConnectionState.DISCONNECTED -> ui { network(false) }
                PeerConnection.PeerConnectionState.CONNECTED -> ui { network(true) }
                else -> Unit
            }
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE && !instantOfferDelivered && instantOfferCallback != null) {
                rtc { deliverInstantOffer() }
            }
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

        // Main-thread ownership. Each staged factory has a fresh DTLS identity. It has no
        // PeerConnection, capture, playout, user credentials or audio focus until taken.
        private var staged: RtcPeer? = null

        fun warm(context: Context, factory: Boolean = false) {
            if (staged != null) return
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

        fun createInstant(context: Context): RtcPeer = RtcPeer(context.applicationContext)

        fun take(context: Context, listener: VoiceListener, dcid: Int? = null): RtcPeer {
            val peer = staged ?: RtcPeer(context)
            staged = null
            peer.preNegotiatedDcid = dcid
            peer.listener = listener
            return peer
        }

        private const val WARP_FIELD_TRIALS =
            "WebRTC-ForceDtls13/Enabled/WebRTC-IceHandshakeDtls/Enabled/WebRTC-Sctp-Snap/Enabled/"

        private fun initialize(app: Context) {
            if (!initialized) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
                    .setFieldTrials(WARP_FIELD_TRIALS)
                    .setEnableInternalTracer(false)
                    .setInjectableLogger({ _, _, _ -> }, Logging.Severity.LS_NONE)
                    .createInitializationOptions())
                initialized = true
            }
        }
    }
}
