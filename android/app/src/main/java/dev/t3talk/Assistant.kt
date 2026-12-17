package dev.t3talk

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.RemoteException
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/** Android may keep this service alive. It owns neither a microphone nor a network connection. */
class TalkAssistant : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        setDisabledShowContext(VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        // Start through the ordinary keyguard. Never dismiss or bypass a secure lock screen.
        showSession(Bundle(), VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE)
    }
}

class TalkSessions : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        object : VoiceInteractionSession(this) {
            override fun onPrepareShow(args: Bundle?, showFlags: Int) {
                super.onPrepareShow(args, showFlags)
                setUiEnabled(false)
            }

            override fun onShow(args: Bundle?, showFlags: Int) {
                super.onShow(args, showFlags)
                val target = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_ASSIST)
                try {
                    startAssistantActivity(target)
                } catch (_: RuntimeException) {
                    // Older OEM implementations may have no assistant activity stack.
                    runCatching { context.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    finish()
                }
            }
        }
}

/**
 * Android 8–11 can set an assistant's recognition component as the system
 * dictation provider. Forward those requests to an installed system recognizer,
 * never to GPT-Live. Android 12+ ignores this attribute for the assistant role.
 */
class LegacyRecognition : RecognitionService() {
    private var engine: SpeechRecognizer? = null

    override fun onStartListening(intent: Intent, listener: Callback) {
        release()
        val target = packageManager.queryIntentServices(Intent(SERVICE_INTERFACE), 0)
            .map { it.serviceInfo }.firstOrNull {
                it.packageName != packageName && it.exported &&
                    it.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
            }
        if (target == null) {
            deliver { listener.error(SpeechRecognizer.ERROR_CLIENT) }
            return
        }
        try {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this, ComponentName(target.packageName, target.name))
            engine = recognizer
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = deliver { listener.readyForSpeech(params) }
                override fun onBeginningOfSpeech() = deliver { listener.beginningOfSpeech() }
                override fun onRmsChanged(rmsdB: Float) = deliver { listener.rmsChanged(rmsdB) }
                override fun onBufferReceived(buffer: ByteArray?) = deliver { listener.bufferReceived(buffer) }
                override fun onEndOfSpeech() = deliver { listener.endOfSpeech() }
                override fun onPartialResults(partialResults: Bundle?) = deliver { listener.partialResults(partialResults) }
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onError(error: Int) {
                    if (engine !== recognizer) return
                    release()
                    deliver { listener.error(error) }
                }
                override fun onResults(results: Bundle?) {
                    if (engine !== recognizer) return
                    release()
                    deliver { listener.results(results) }
                }
            })
            recognizer.startListening(intent)
        } catch (_: RuntimeException) {
            release()
            deliver { listener.error(SpeechRecognizer.ERROR_CLIENT) }
        }
    }

    private fun deliver(block: () -> Unit) {
        try { block() } catch (_: RemoteException) { release() }
    }

    override fun onStopListening(listener: Callback) { engine?.stopListening() }
    override fun onCancel(listener: Callback) { release() }
    override fun onDestroy() { release(); super.onDestroy() }
    private fun release() { val old = engine; engine = null; old?.destroy() }
}
