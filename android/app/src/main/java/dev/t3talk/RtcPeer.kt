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
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.Executors

internal interface VoicePeer {
    fun connect()
    fun answer(sdp: String)
    fun send(text: String)
    fun microphone(enabled: Boolean)
    fun playout(enabled: Boolean) = Unit
    fun gain(multiplier: Double) = Unit
    fun shutdown(closeFrame: String?)
}

internal interface VoiceListener {
    fun offer(sdp: String)
    fun event(payload: String)
    fun network(connected: Boolean)
    fun level(value: Float)
    fun playback(value: Float)
    fun failed(message: String)
}

/** A sole WebRTC peer. Only the data channel carries text. No recording or audio files. */
internal class RtcPeer(context: Context, private val listener: VoiceListener) : VoicePeer {
    private val app = context.applicationContext
    @Volatile private var closed = false
    private var pc: PeerConnection? = null
    private var channel: DataChannel? = null
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var source: AudioSource? = null
    private var mic: AudioTrack? = null
    // Owned and disposed by PeerConnection. Do not retain tracks from onTrack callbacks.
    private var incoming: AudioTrack? = null
    @Volatile private var awaitFirstFrame = false
    private var receiveGain = 1.0
    private val capture = VoiceEnergy()
    private val output = VoiceEnergy()
    val testToneRms get() = output.testRms

    private fun ui(action: VoiceListener.() -> Unit) {
        main.post { if (!closed) listener.action() }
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

    override fun connect() = rtc {
        VoiceTiming.mark("native")
        if (!initialized) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
                .setEnableInternalTracer(false)
                .setInjectableLogger({ _, _, _ -> }, Logging.Severity.LS_NONE)
                .createInitializationOptions())
            initialized = true
        }
        VoiceTiming.mark("library")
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
            .setSamplesReadyCallback { samples ->
                if (BuildConfig.TEST_TONE && awaitFirstFrame) {
                    awaitFirstFrame = false
                    VoiceTiming.mark("capture")
                }
                capture.push(samples.data, SystemClock.elapsedRealtime())?.let { value -> ui { level(value) } }
            }
            .setPlaybackSamplesReadyCallback { samples ->
                output.push(samples.data, SystemClock.elapsedRealtime())?.let { value -> ui { playback(value) } }
            }
            .createAudioDeviceModule()
        adm = module
        module.setMicrophoneMute(true)
        val f = PeerConnectionFactory.builder().setAudioDeviceModule(module).createPeerConnectionFactory()
        factory = f
        VoiceTiming.mark("factory")
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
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
        channel = peer.createDataChannel("oai-events", DataChannel.Init()).also { it.registerObserver(dataEvents) }
        peer.createOffer(object : Signals() {
            override fun onCreateSuccess(description: SessionDescription) = rtc {
                peer.setLocalDescription(object : Signals() {
                    override fun onSetSuccess() = ui { offer(description.description) }
                }, description)
            }
        }, MediaConstraints())
    }

    private fun audioError() = ui { failed("Mikrofon oder Audioausgabe ist gerade nicht verfügbar.") }

    override fun answer(sdp: String) = rtc {
        pc?.setRemoteDescription(object : Signals() {
            override fun onSetSuccess() = rtc {
                // In Unified Plan, read receivers only after SDP has been applied. Calling
                // getReceivers() again would dispose the wrappers returned by the first call.
                incoming = pc?.receivers?.firstNotNullOfOrNull { it.track() as? AudioTrack }
                incoming?.setVolume(receiveGain)
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    override fun gain(multiplier: Double) = rtc {
        receiveGain = multiplier
        incoming?.setVolume(receiveGain)
    }

    override fun microphone(enabled: Boolean) = rtc {
        adm?.setMicrophoneMute(!enabled)
        mic?.setEnabled(enabled)
        if (BuildConfig.TEST_TONE) awaitFirstFrame = enabled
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
        engine.execute {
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
            runCatching { pc?.dispose() }
            runCatching { mic?.dispose() }
            runCatching { source?.dispose() }
            runCatching { factory?.dispose() }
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
                if (payload.contains("session.closed")) dispose()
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
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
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
    }
}
