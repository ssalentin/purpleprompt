package dev.t3talk

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.Executor

internal interface PhoneEngine {
    fun start()
    fun listen(enabled: Boolean)
    fun playout(enabled: Boolean)
    fun speak(text: String)
    fun close()
}

internal interface PhoneEvents {
    fun ready()
    fun input(text: String)
    fun listening(active: Boolean)
    fun speaking(active: Boolean)
    fun level(value: Float)
    fun failure(message: String)
}

/**
 * Standalone Android hands-free conversational speech engine backed by the device's default
 * [SpeechRecognizer] and [TextToSpeech] providers.
 *
 * All [PhoneEngine] methods must be called on the main thread and all [PhoneEvents] callbacks are
 * delivered on the main thread. Audio focus, communication mode, Bluetooth/speaker routing, wake
 * locks, foreground service lifecycle, and runtime permissions are owned by the caller.
 */
internal class PhoneSpeech internal constructor(
    private val controller: PhoneSpeechController,
) : PhoneEngine {

    constructor(context: Context, speech: Speech, events: PhoneEvents) : this(
        PhoneSpeechController(
            speech = speech,
            events = events,
            platform = AndroidPhoneSpeechPlatform(context),
        ),
    )

    override fun start() = controller.start()
    override fun listen(enabled: Boolean) = controller.listen(enabled)
    override fun playout(enabled: Boolean) = controller.playout(enabled)
    override fun speak(text: String) = controller.speak(text)
    override fun close() = controller.close()
}

internal class AndroidPhoneSpeechPlatform(
    context: Context,
) : PhoneSpeechPlatform {

    private val appContext: Context = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            command.run()
        } else {
            mainHandler.post(command)
        }
    }

    override fun defaultLocale(): Locale = Locale.getDefault()

    override fun uptimeMillis(): Long = SystemClock.uptimeMillis()

    override fun postDelayed(delayMs: Long, task: Runnable) {
        mainHandler.postDelayed(task, delayMs)
    }

    override fun cancelCallback(task: Runnable) {
        mainHandler.removeCallbacks(task)
    }

    override fun isAsrAvailable(): Boolean =
        hasDefaultRecognitionProvider(appContext) || hasOnDeviceRecognitionProvider(appContext)

    override fun createAsr(): AsrHandle? {
        if (hasDefaultRecognitionProvider(appContext)) {
            val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }.getOrNull()
            if (recognizer != null) {
                return AndroidAsrHandle(
                    appContext = appContext,
                    recognizer = recognizer,
                    onDeviceOnly = false,
                    mainHandler = mainHandler,
                    mainExecutor = mainExecutor,
                )
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasOnDeviceRecognitionProvider(appContext)) {
            val recognizer = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) }.getOrNull()
            if (recognizer != null) {
                return AndroidAsrHandle(
                    appContext = appContext,
                    recognizer = recognizer,
                    onDeviceOnly = true,
                    mainHandler = mainHandler,
                    mainExecutor = mainExecutor,
                )
            }
        }
        return null
    }

    override fun initTts(onResult: (TtsHandle?) -> Unit): () -> Unit {
        var engineRef: TextToSpeech? = null
        var finished = false
        val engine = TextToSpeech(appContext) { status ->
            mainHandler.post {
                if (finished) return@post
                finished = true
                val tts = engineRef
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    onResult(AndroidTtsHandle(tts, mainHandler))
                } else {
                    runCatching { tts?.stop() }
                    runCatching { tts?.shutdown() }
                    onResult(null)
                }
            }
        }
        engineRef = engine
        return {
            if (!finished) {
                finished = true
                runCatching { engine.stop() }
                runCatching { engine.shutdown() }
            }
        }
    }
}

internal fun hasDefaultRecognitionProvider(context: Context): Boolean {
    val available = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
    if (!available) return false

    // Ignore Purple Prompt's own LegacyRecognition forwarding stub when no real provider is installed.
    val services = runCatching {
        context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
    }.getOrNull().orEmpty()
    if (services.isEmpty()) return true

    val legacyName = LegacyRecognition::class.java.name
    return services.any { info ->
        val si = info.serviceInfo
        si == null || !(si.packageName == context.packageName && si.name == legacyName)
    }
}

private fun hasOnDeviceRecognitionProvider(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

internal fun buildRecognitionIntent(
    packageName: String,
    request: AsrRequest,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
    if (!request.languageTag.isNullOrBlank()) {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, request.languageTag)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, request.languageTag)
    }
    if (request.preferOffline) {
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
    }
    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
        putExtra(
            RecognizerIntent.EXTRA_ENABLE_FORMATTING,
            RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY,
        )
    }
}

private class AndroidAsrHandle(
    private val appContext: Context,
    private val recognizer: SpeechRecognizer,
    override val onDeviceOnly: Boolean,
    private val mainHandler: Handler,
    private val mainExecutor: Executor,
) : AsrHandle {

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    override fun checkSupport(
        request: AsrRequest,
        onResult: (AsrSupport) -> Unit,
        onError: (Int) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val intent = buildRecognitionIntent(appContext.packageName, request)
        recognizer.checkRecognitionSupport(
            intent,
            mainExecutor,
            object : RecognitionSupportCallback {
                override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                    val support = AsrSupport(
                        installedOnDeviceLanguages = recognitionSupport.installedOnDeviceLanguages.orEmpty(),
                        onlineLanguages = recognitionSupport.onlineLanguages.orEmpty(),
                    )
                    onMain { onResult(support) }
                }

                override fun onError(error: Int) {
                    onMain { onError(error) }
                }
            },
        )
    }

    override fun startListening(request: AsrRequest, callbacks: AsrCallbacks) {
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = onMain { callbacks.onReadyForSpeech() }
            override fun onBeginningOfSpeech() = onMain { callbacks.onBeginningOfSpeech() }
            override fun onRmsChanged(rmsdB: Float) = onMain { callbacks.onRmsChanged(rmsdB) }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = onMain { callbacks.onEndOfSpeech() }
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onResults(results: Bundle?) {
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                onMain { callbacks.onResults(list) }
            }

            override fun onError(error: Int) = onMain { callbacks.onError(error) }
        })
        recognizer.startListening(buildRecognitionIntent(appContext.packageName, request))
    }

    override fun cancel() {
        recognizer.cancel()
    }

    override fun destroy() {
        recognizer.destroy()
    }
}

private class AndroidTtsHandle(
    private val tts: TextToSpeech,
    private val mainHandler: Handler,
) : TtsHandle {

    @Volatile
    private var activeCallbacks: TtsCallbacks? = null

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val id = utteranceId ?: return
                mainHandler.post { activeCallbacks?.onStart(id) }
            }

            override fun onDone(utteranceId: String?) {
                val id = utteranceId ?: return
                mainHandler.post { activeCallbacks?.onDone(id) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                val id = utteranceId ?: return
                mainHandler.post { activeCallbacks?.onStop(id, interrupted) }
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onError(utteranceId: String?) {
                val id = utteranceId ?: return
                mainHandler.post { activeCallbacks?.onError(id, TextToSpeech.ERROR) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                val id = utteranceId ?: return
                mainHandler.post { activeCallbacks?.onError(id, errorCode) }
            }
        })
    }

    override val maxSpeechInputLength: Int
        get() = runCatching { TextToSpeech.getMaxSpeechInputLength() }
            .getOrDefault(PhoneSpeechController.DEFAULT_MAX_TTS_LENGTH)

    override fun configure(
        targetLocales: List<Locale>,
        deviceLocale: Locale,
        speechRate: Float,
        pitch: Float,
    ): TtsConfigOutcome {
        runCatching {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        }
        runCatching { tts.setSpeechRate(speechRate) }
        runCatching { tts.setPitch(pitch) }

        val voicesByName = LinkedHashMap<String, Voice>()
        val options = ArrayList<TtsVoiceOption>()
        val rawVoices = runCatching { tts.voices }.getOrNull().orEmpty()
        for (voice in rawVoices) {
            val name = voice.name ?: continue
            val locale = voice.locale ?: continue
            val features = runCatching { voice.features }.getOrNull().orEmpty()
            val notInstalled = features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            voicesByName[name] = voice
            options.add(
                TtsVoiceOption(
                    name = name,
                    locale = locale,
                    quality = voice.quality,
                    latency = voice.latency,
                    networkRequired = voice.isNetworkConnectionRequired,
                    notInstalled = notInstalled,
                ),
            )
        }
        val defaultVoiceName = runCatching { tts.defaultVoice?.name }.getOrNull()

        fun tryVoices(ranked: List<TtsVoiceOption>): Boolean {
            for (option in ranked) {
                val voice = voicesByName[option.name] ?: continue
                if (runCatching { tts.setVoice(voice) }.getOrDefault(TextToSpeech.ERROR) == TextToSpeech.SUCCESS) {
                    return true
                }
            }
            return false
        }

        fun tryLanguages(locales: List<Locale>): Boolean {
            for (locale in locales) {
                val status = runCatching { tts.setLanguage(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
                if (status >= TextToSpeech.LANG_AVAILABLE) {
                    return true
                }
            }
            return false
        }

        // 1. Prefer an installed offline voice in the requested language, then online voice, then setLanguage.
        if (tryVoices(rankTargetTtsVoices(options, targetLocales, defaultVoiceName))) {
            return TtsConfigOutcome.READY
        }
        if (tryLanguages(targetLocales)) {
            return TtsConfigOutcome.READY
        }

        // 2. Functional fallback to any available voice/language on the device if the requested one is missing.
        if (tryVoices(rankFallbackTtsVoices(options, deviceLocale, defaultVoiceName))) {
            return TtsConfigOutcome.READY
        }
        val fallbackLocales = linkedSetOf(
            deviceLocale,
            Locale.GERMANY,
            Locale.GERMAN,
            Locale.US,
            Locale.ENGLISH,
        ).toList()
        if (tryLanguages(fallbackLocales)) {
            return TtsConfigOutcome.READY
        }

        return TtsConfigOutcome.MISSING_DATA
    }

    override fun speak(text: String, utteranceId: String, callbacks: TtsCallbacks): Boolean {
        activeCallbacks = callbacks
        val result = runCatching {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            activeCallbacks = null
            return false
        }
        return true
    }

    override fun stop() {
        activeCallbacks = null
        tts.stop()
    }

    override fun shutdown() {
        activeCallbacks = null
        runCatching { tts.setOnUtteranceProgressListener(null) }
        runCatching { tts.stop() }
        runCatching { tts.shutdown() }
    }
}
