package dev.t3talk

import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.ArrayDeque
import java.util.Locale

internal data class AsrRequest(
    val languageTag: String?,
    val preferOffline: Boolean,
)

internal data class AsrSupport(
    val installedOnDeviceLanguages: List<String>,
    val onlineLanguages: List<String>,
)

internal data class TtsVoiceOption(
    val name: String,
    val locale: Locale,
    val quality: Int,
    val latency: Int,
    val networkRequired: Boolean,
    val notInstalled: Boolean,
)

internal enum class TtsConfigOutcome {
    READY,
    MISSING_DATA,
}

internal interface AsrCallbacks {
    fun onReadyForSpeech()
    fun onBeginningOfSpeech()
    fun onRmsChanged(rmsdB: Float)
    fun onEndOfSpeech()
    fun onResults(candidates: List<String>)
    fun onError(errorCode: Int)
}

internal interface AsrHandle {
    val onDeviceOnly: Boolean
    fun checkSupport(request: AsrRequest, onResult: (AsrSupport) -> Unit, onError: (Int) -> Unit)
    fun startListening(request: AsrRequest, callbacks: AsrCallbacks)
    fun cancel()
    fun destroy()
}

internal interface TtsCallbacks {
    fun onStart(utteranceId: String)
    fun onDone(utteranceId: String)
    fun onStop(utteranceId: String, interrupted: Boolean)
    fun onError(utteranceId: String, errorCode: Int)
}

internal interface TtsHandle {
    val maxSpeechInputLength: Int
    fun configure(
        targetLocales: List<Locale>,
        deviceLocale: Locale,
        speechRate: Float,
        pitch: Float,
    ): TtsConfigOutcome

    fun speak(text: String, utteranceId: String, callbacks: TtsCallbacks): Boolean
    fun stop()
    fun shutdown()
}

internal interface PhoneSpeechPlatform {
    fun defaultLocale(): Locale
    fun uptimeMillis(): Long
    fun postDelayed(delayMs: Long, task: Runnable)
    fun cancelCallback(task: Runnable)

    fun isAsrAvailable(): Boolean
    fun createAsr(): AsrHandle?
    fun initTts(onResult: (TtsHandle?) -> Unit): () -> Unit
}

/**
 * Pure main-thread half-duplex conversational state machine behind [PhoneSpeech].
 *
 * Coordinates continuous Android speech recognition with sequential queued TTS output,
 * offline preference with functional fallback, bounded retry backoff, Maps playout suspension,
 * and strict generation guards against stale asynchronous hardware callbacks.
 */
internal class PhoneSpeechController(
    private val speech: Speech,
    private val events: PhoneEvents,
    private val platform: PhoneSpeechPlatform,
) : PhoneEngine {

    private enum class Lifecycle { IDLE, STARTING, READY, CLOSED }
    private enum class AsrState { IDLE, STARTING, ACTIVE, WAITING_RETRY }

    private var lifecycle = Lifecycle.IDLE
    private var readyEmitted = false
    private var inReadyCallback = false

    private var desiredListening = false
    private var playoutEnabled = true
    private var reportedListening = false
    private var reportedSpeaking = false

    private var sessionId = 0L

    private var asr: AsrHandle? = null
    private var asrGeneration = 0L
    private var asrState = AsrState.IDLE
    private var activeAsrAttemptId = 0L
    private var asrAttemptSeq = 0L
    private var asrAttemptStartUptimeMs = 0L
    private var activeAsrRequest: AsrRequest? = null
    private var asrEverSucceeded = false
    private var asrCandidates: List<AsrRequest> = emptyList()
    private var asrCandidateIndex = 0
    private var rapidNoSpeechCount = 0
    private var consecutiveTransientErrors = 0

    private var tts: TtsHandle? = null
    private var cancelPendingTtsInit: (() -> Unit)? = null
    private val speechQueue = ArrayDeque<String>()
    private var activeUtteranceId: String? = null
    private var activeUtteranceText: String? = null
    private var utteranceSeq = 0L
    private var lastTtsEndUptimeMs = -1L

    private var ttsInitTimeoutTask: Runnable? = null
    private var asrRetryTask: Runnable? = null
    private var asrStartTimeoutTask: Runnable? = null
    private var asrResultTimeoutTask: Runnable? = null
    private var ttsStartTimeoutTask: Runnable? = null
    private var ttsDoneTimeoutTask: Runnable? = null

    private val speechRate: Float = speechRateFor(speech.pace)
    private val speechPitch: Float = speechPitchFor(speech.pitch)
    private val languageLabel: String = languages[speech.language] ?: speech.language.ifBlank { "Deutsch" }

    override fun start() {
        if (lifecycle != Lifecycle.IDLE) return
        lifecycle = Lifecycle.STARTING
        val currentSession = ++sessionId

        if (!platform.isAsrAvailable()) {
            fail(MSG_ASR_UNAVAILABLE)
            return
        }

        val recognizer = runCatching { platform.createAsr() }.getOrNull()
        if (recognizer == null) {
            fail(MSG_ASR_UNAVAILABLE)
            return
        }
        asr = recognizer
        val gen = ++asrGeneration
        val plan = resolveLanguagePlan(speech.language, platform.defaultLocale())
        asrCandidates = buildAsrCandidates(plan, recognizer.onDeviceOnly)
        asrCandidateIndex = 0
        probeAsrSupport(currentSession, gen, recognizer, plan)

        val timeoutTask = Runnable {
            if (lifecycle == Lifecycle.STARTING && sessionId == currentSession) {
                fail(MSG_TTS_TIMEOUT)
            }
        }
        ttsInitTimeoutTask = timeoutTask
        platform.postDelayed(TTS_INIT_TIMEOUT_MS, timeoutTask)

        try {
            cancelPendingTtsInit = platform.initTts { handle ->
                onTtsInitialized(currentSession, handle)
            }
        } catch (_: Throwable) {
            fail(MSG_TTS_INIT_FAILED)
        }
    }

    override fun listen(enabled: Boolean) {
        if (lifecycle == Lifecycle.CLOSED) return
        if (desiredListening == enabled) return
        desiredListening = enabled

        if (!enabled) {
            stopAsr(emitNotListening = true)
            return
        }

        if (lifecycle != Lifecycle.READY || inReadyCallback) return
        reconcile()
    }

    override fun playout(enabled: Boolean) {
        if (lifecycle == Lifecycle.CLOSED) return
        if (playoutEnabled == enabled) return
        playoutEnabled = enabled

        if (!enabled) {
            suspendTtsOutput()
            return
        }

        if (lifecycle != Lifecycle.READY || inReadyCallback) return
        reconcile()
    }

    override fun speak(text: String) {
        if (lifecycle == Lifecycle.CLOSED) return
        val maxLen = (tts?.maxSpeechInputLength ?: DEFAULT_MAX_TTS_LENGTH).coerceIn(MIN_TTS_CHUNK_LENGTH, MAX_TTS_CHUNK_LENGTH)
        val chunks = splitForTts(text, maxLen)
        if (chunks.isEmpty()) return
        for (chunk in chunks) {
            speechQueue.addLast(chunk)
        }
        if (lifecycle != Lifecycle.READY || inReadyCallback) return
        reconcile()
    }

    override fun close() {
        if (lifecycle == Lifecycle.CLOSED) return
        teardown()
    }

    // -------------------------------------------------------------------------
    // Initialization & Support Probing
    // -------------------------------------------------------------------------

    private fun probeAsrSupport(
        currentSession: Long,
        gen: Long,
        recognizer: AsrHandle,
        plan: LanguagePlan,
    ) {
        val probe = asrCandidates.firstOrNull() ?: return
        runCatching {
            recognizer.checkSupport(
                request = probe,
                onResult = { support ->
                    if (lifecycle == Lifecycle.CLOSED || sessionId != currentSession || asrGeneration != gen) return@checkSupport
                    if (asrEverSucceeded) return@checkSupport
                    val refined = refineAsrCandidates(plan, support, recognizer.onDeviceOnly)
                    if (refined.isNotEmpty()) {
                        asrCandidates = refined
                        asrCandidateIndex = 0
                    }
                },
                onError = { /* Best-effort probe; keep runtime fallback candidates. */ },
            )
        }
    }

    private fun onTtsInitialized(currentSession: Long, handle: TtsHandle?) {
        if (lifecycle != Lifecycle.STARTING || sessionId != currentSession) {
            runCatching { handle?.stop() }
            runCatching { handle?.shutdown() }
            return
        }

        cancelPendingTtsInit = null
        cancelTtsInitTimeout()

        if (handle == null) {
            fail(MSG_TTS_INIT_FAILED)
            return
        }

        tts = handle
        val plan = resolveLanguagePlan(speech.language, platform.defaultLocale())
        val outcome = runCatching {
            handle.configure(
                targetLocales = plan.ttsLocales,
                deviceLocale = platform.defaultLocale(),
                speechRate = speechRate,
                pitch = speechPitch,
            )
        }.getOrElse {
            fail(MSG_TTS_INIT_FAILED)
            return
        }

        if (outcome != TtsConfigOutcome.READY) {
            fail(MSG_TTS_MISSING_DATA)
            return
        }

        // Re-chunk any utterances queued before TTS reported its actual maxSpeechInputLength.
        if (speechQueue.isNotEmpty()) {
            val maxLen = handle.maxSpeechInputLength.coerceIn(MIN_TTS_CHUNK_LENGTH, MAX_TTS_CHUNK_LENGTH)
            val rechunked = ArrayDeque<String>(speechQueue.size)
            while (speechQueue.isNotEmpty()) {
                for (chunk in splitForTts(speechQueue.removeFirst(), maxLen)) {
                    rechunked.addLast(chunk)
                }
            }
            speechQueue.addAll(rechunked)
        }

        lifecycle = Lifecycle.READY
        if (!readyEmitted) {
            readyEmitted = true
            inReadyCallback = true
            try {
                events.ready()
            } finally {
                inReadyCallback = false
            }
        }

        if (lifecycle == Lifecycle.READY) {
            reconcile()
        }
    }

    // -------------------------------------------------------------------------
    // Half-Duplex Arbitration
    // -------------------------------------------------------------------------

    private val ttsWantsFloor: Boolean
        get() = activeUtteranceId != null || (playoutEnabled && speechQueue.isNotEmpty())

    private fun reconcile() {
        if (lifecycle != Lifecycle.READY) return

        if (ttsWantsFloor) {
            stopAsr(emitNotListening = true)
            if (activeUtteranceId == null && playoutEnabled && speechQueue.isNotEmpty()) {
                startNextUtterance()
            }
            return
        }

        if (!desiredListening) {
            stopAsr(emitNotListening = true)
            return
        }

        if (asrState != AsrState.IDLE) return

        val remainingEchoGuard = remainingTtsEchoGuardMs()
        if (remainingEchoGuard > 0L) {
            scheduleAsrStart(remainingEchoGuard)
            return
        }

        // If speech is suspended (playout=false), defer mic open by one tiny turn so a
        // back-to-back listen(true)+playout(true) resume from Maps does not churn ASR.
        if (!playoutEnabled && speechQueue.isNotEmpty()) {
            scheduleAsrStart(SUSPENDED_PLAYOUT_ASR_DEFER_MS)
            return
        }

        beginAsrAttempt()
    }

    private fun remainingTtsEchoGuardMs(): Long {
        if (lastTtsEndUptimeMs < 0L) return 0L
        val elapsed = platform.uptimeMillis() - lastTtsEndUptimeMs
        return (TTS_RESUME_DELAY_MS - elapsed).coerceAtLeast(0L)
    }

    // -------------------------------------------------------------------------
    // TTS Output & Queueing
    // -------------------------------------------------------------------------

    private fun startNextUtterance() {
        if (lifecycle != Lifecycle.READY || !playoutEnabled || activeUtteranceId != null) return
        val engine = tts ?: return
        val text = speechQueue.pollFirst() ?: return

        val currentSession = sessionId
        val utteranceId = "t3talk-$currentSession-${++utteranceSeq}"
        activeUtteranceId = utteranceId
        activeUtteranceText = text

        val callbacks = object : TtsCallbacks {
            override fun onStart(utteranceId: String) = handleTtsStart(currentSession, utteranceId)
            override fun onDone(utteranceId: String) = handleTtsDone(currentSession, utteranceId)
            override fun onStop(utteranceId: String, interrupted: Boolean) = handleTtsStop(currentSession, utteranceId)
            override fun onError(utteranceId: String, errorCode: Int) = handleTtsError(currentSession, utteranceId, errorCode)
        }

        val accepted = runCatching { engine.speak(text, utteranceId, callbacks) }.getOrDefault(false)
        if (!accepted) {
            activeUtteranceId = null
            activeUtteranceText = null
            fail(ttsErrorMessage(TextToSpeech.ERROR))
            return
        }

        scheduleTtsStartWatchdog(currentSession, utteranceId)
    }

    private fun handleTtsStart(currentSession: Long, utteranceId: String) {
        if (lifecycle != Lifecycle.READY || sessionId != currentSession || utteranceId != activeUtteranceId) return
        cancelTtsStartWatchdog()
        val text = activeUtteranceText.orEmpty()
        scheduleTtsDoneWatchdog(currentSession, utteranceId, text)
        setSpeaking(true)
    }

    private fun handleTtsDone(currentSession: Long, utteranceId: String) {
        if (lifecycle != Lifecycle.READY || sessionId != currentSession || utteranceId != activeUtteranceId) return
        cancelTtsWatchdogs()
        activeUtteranceId = null
        activeUtteranceText = null
        lastTtsEndUptimeMs = platform.uptimeMillis()

        if (playoutEnabled && speechQueue.isNotEmpty()) {
            startNextUtterance()
            return
        }

        setSpeaking(false)
        if (lifecycle == Lifecycle.READY) {
            reconcile()
        }
    }

    private fun handleTtsStop(currentSession: Long, utteranceId: String) {
        if (lifecycle != Lifecycle.READY || sessionId != currentSession || utteranceId != activeUtteranceId) return
        cancelTtsWatchdogs()
        activeUtteranceId = null
        activeUtteranceText = null
        lastTtsEndUptimeMs = platform.uptimeMillis()

        if (playoutEnabled && speechQueue.isNotEmpty()) {
            startNextUtterance()
            return
        }

        setSpeaking(false)
        if (lifecycle == Lifecycle.READY) {
            reconcile()
        }
    }

    private fun handleTtsError(currentSession: Long, utteranceId: String, errorCode: Int) {
        if (lifecycle != Lifecycle.READY || sessionId != currentSession || utteranceId != activeUtteranceId) return
        cancelTtsWatchdogs()
        activeUtteranceId = null
        activeUtteranceText = null
        lastTtsEndUptimeMs = platform.uptimeMillis()

        if (errorCode == TextToSpeech.ERROR_INVALID_REQUEST) {
            if (playoutEnabled && speechQueue.isNotEmpty()) {
                startNextUtterance()
            } else {
                setSpeaking(false)
                if (lifecycle == Lifecycle.READY) reconcile()
            }
            return
        }

        fail(ttsErrorMessage(errorCode))
    }

    private fun suspendTtsOutput() {
        cancelTtsWatchdogs()
        val interruptedText = activeUtteranceText
        val wasInFlight = activeUtteranceId != null
        activeUtteranceId = null
        activeUtteranceText = null

        if (wasInFlight) {
            if (interruptedText != null) {
                speechQueue.addFirst(interruptedText)
            }
            lastTtsEndUptimeMs = platform.uptimeMillis()
            runCatching { tts?.stop() }
        }
        setSpeaking(false)
    }

    private fun scheduleTtsStartWatchdog(currentSession: Long, utteranceId: String) {
        cancelTtsStartWatchdog()
        val task = Runnable {
            if (lifecycle == Lifecycle.READY && sessionId == currentSession && activeUtteranceId == utteranceId) {
                activeUtteranceId = null
                activeUtteranceText = null
                fail(MSG_TTS_TIMEOUT)
            }
        }
        ttsStartTimeoutTask = task
        platform.postDelayed(TTS_START_TIMEOUT_MS, task)
    }

    private fun scheduleTtsDoneWatchdog(currentSession: Long, utteranceId: String, text: String) {
        cancelTtsDoneWatchdog()
        val perCharMs = (TTS_DONE_WATCHDOG_MS_PER_CHAR / speechRate.coerceAtLeast(0.5f)).toLong()
        val timeoutMs = maxOf(TTS_DONE_WATCHDOG_MIN_MS, text.length * perCharMs + TTS_DONE_WATCHDOG_MARGIN_MS)
        val task = Runnable {
            if (lifecycle == Lifecycle.READY && sessionId == currentSession && activeUtteranceId == utteranceId) {
                runCatching { tts?.stop() }
                handleTtsStop(currentSession, utteranceId)
            }
        }
        ttsDoneTimeoutTask = task
        platform.postDelayed(timeoutMs, task)
    }

    // -------------------------------------------------------------------------
    // ASR Continuous Recognition & Error Recovery
    // -------------------------------------------------------------------------

    private fun beginAsrAttempt() {
        if (lifecycle != Lifecycle.READY || !desiredListening || ttsWantsFloor) return

        cancelAsrTimers()
        val recognizer = ensureAsr() ?: run {
            fail(MSG_ASR_UNAVAILABLE)
            return
        }

        val request = asrCandidates.getOrNull(asrCandidateIndex) ?: AsrRequest(languageTag = null, preferOffline = false)
        val currentSession = sessionId
        val gen = asrGeneration
        val attemptId = ++asrAttemptSeq
        activeAsrAttemptId = attemptId
        activeAsrRequest = request
        asrState = AsrState.STARTING
        asrAttemptStartUptimeMs = platform.uptimeMillis()

        val callbacks = object : AsrCallbacks {
            override fun onReadyForSpeech() = handleAsrReady(currentSession, gen, attemptId)
            override fun onBeginningOfSpeech() = handleAsrBeginning(currentSession, gen, attemptId)
            override fun onRmsChanged(rmsdB: Float) = handleAsrRms(currentSession, gen, attemptId, rmsdB)
            override fun onEndOfSpeech() = handleAsrEndOfSpeech(currentSession, gen, attemptId)
            override fun onResults(candidates: List<String>) = handleAsrResults(currentSession, gen, attemptId, candidates)
            override fun onError(errorCode: Int) = handleAsrError(currentSession, gen, attemptId, errorCode)
        }

        scheduleAsrStartWatchdog(currentSession, gen, attemptId)

        try {
            recognizer.startListening(request, callbacks)
        } catch (_: SecurityException) {
            activeAsrAttemptId = 0L
            activeAsrRequest = null
            cancelAsrStartWatchdog()
            asrState = AsrState.IDLE
            fail(asrErrorMessage(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
        } catch (_: Throwable) {
            activeAsrAttemptId = 0L
            activeAsrRequest = null
            cancelAsrStartWatchdog()
            asrState = AsrState.IDLE
            handleRecoverableAsrFailure(
                errorCode = SpeechRecognizer.ERROR_CLIENT,
                recreate = true,
            )
        }
    }

    private fun handleAsrReady(currentSession: Long, gen: Long, attemptId: Long) {
        if (!isCurrentAsrAttempt(currentSession, gen, attemptId)) return
        cancelAsrStartWatchdog()
        asrState = AsrState.ACTIVE
        setListening(true)
    }

    private fun handleAsrBeginning(currentSession: Long, gen: Long, attemptId: Long) {
        if (!isCurrentAsrAttempt(currentSession, gen, attemptId)) return
        cancelAsrStartWatchdog()
        asrState = AsrState.ACTIVE
        rapidNoSpeechCount = 0
        setListening(true)
    }

    private fun handleAsrRms(currentSession: Long, gen: Long, attemptId: Long, rmsdB: Float) {
        if (!isCurrentAsrAttempt(currentSession, gen, attemptId)) return
        if (!desiredListening || ttsWantsFloor) return
        cancelAsrStartWatchdog()
        events.level(normalizeRmsDb(rmsdB))
    }

    private fun handleAsrEndOfSpeech(currentSession: Long, gen: Long, attemptId: Long) {
        if (!isCurrentAsrAttempt(currentSession, gen, attemptId)) return
        cancelAsrStartWatchdog()
        scheduleAsrResultWatchdog(currentSession, gen, attemptId)
    }

    private fun handleAsrResults(
        currentSession: Long,
        gen: Long,
        attemptId: Long,
        candidates: List<String>,
    ) {
        if (!isCurrentAsrAttempt(currentSession, gen, attemptId)) return
        activeAsrAttemptId = 0L
        activeAsrRequest = null
        cancelAsrWatchdogs()
        asrState = AsrState.IDLE

        val text = candidates.firstOrNull { it.isNotBlank() }?.trim()
        if (text == null) {
            scheduleNoSpeechRetry()
            return
        }

        asrEverSucceeded = true
        rapidNoSpeechCount = 0
        consecutiveTransientErrors = 0
        events.input(text)

        if (lifecycle != Lifecycle.READY) return
        if (ttsWantsFloor) {
            stopAsr(emitNotListening = true)
            if (activeUtteranceId == null && playoutEnabled && speechQueue.isNotEmpty()) {
                startNextUtterance()
            }
            return
        }
        if (desiredListening) {
            if (asrState == AsrState.IDLE) {
                scheduleAsrStart(ASR_RESTART_DELAY_MS)
            }
        } else {
            setListening(false)
        }
    }

    private fun handleAsrError(currentSession: Long, gen: Long, attemptId: Long, errorCode: Int) {
        if (!isCurrentAsrAttempt(currentSession, gen, attemptId)) return
        val failedRequest = activeAsrRequest
        activeAsrAttemptId = 0L
        activeAsrRequest = null
        cancelAsrWatchdogs()
        asrState = AsrState.IDLE

        if (!desiredListening || ttsWantsFloor) {
            setListening(false)
            return
        }

        when (errorCode) {
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
            -> {
                scheduleNoSpeechRetry()
            }

            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                fail(asrErrorMessage(errorCode))
            }

            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
            -> {
                if (advanceAsrCandidate(failedRequest)) {
                    scheduleAsrStart(ASR_FALLBACK_DELAY_MS)
                } else {
                    fail(asrErrorMessage(errorCode))
                }
            }

            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER,
            -> {
                // Some providers report network/server errors when EXTRA_PREFER_OFFLINE is set
                // without an installed language pack. Try an online fallback candidate once first.
                if (failedRequest?.preferOffline == true && advanceAsrCandidate(failedRequest)) {
                    scheduleAsrStart(ASR_FALLBACK_DELAY_MS)
                } else {
                    handleRecoverableAsrFailure(errorCode = errorCode, recreate = false)
                }
            }

            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                runCatching { asr?.cancel() }
                handleRecoverableAsrFailure(
                    errorCode = errorCode,
                    recreate = consecutiveTransientErrors >= 1,
                )
            }

            SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
            SpeechRecognizer.ERROR_CLIENT,
            -> {
                handleRecoverableAsrFailure(errorCode = errorCode, recreate = true)
            }

            SpeechRecognizer.ERROR_AUDIO -> {
                handleRecoverableAsrFailure(
                    errorCode = errorCode,
                    recreate = consecutiveTransientErrors >= 1,
                )
            }

            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> {
                handleRecoverableAsrFailure(errorCode = errorCode, recreate = false)
            }

            else -> {
                handleRecoverableAsrFailure(errorCode = errorCode, recreate = true)
            }
        }
    }

    private fun scheduleNoSpeechRetry() {
        val elapsed = platform.uptimeMillis() - asrAttemptStartUptimeMs
        val delayMs = if (elapsed >= NORMAL_SILENCE_SESSION_MS) {
            rapidNoSpeechCount = 0
            consecutiveTransientErrors = 0
            NO_SPEECH_BASE_DELAY_MS
        } else {
            val shift = rapidNoSpeechCount.coerceAtMost(4)
            rapidNoSpeechCount++
            (NO_SPEECH_BASE_DELAY_MS shl shift).coerceAtMost(NO_SPEECH_MAX_DELAY_MS)
        }
        scheduleAsrStart(delayMs)
    }

    private fun handleRecoverableAsrFailure(errorCode: Int, recreate: Boolean) {
        consecutiveTransientErrors++
        val maxRetries = if (errorCode == SpeechRecognizer.ERROR_TOO_MANY_REQUESTS) {
            MAX_RATE_LIMIT_RETRIES
        } else {
            MAX_TRANSIENT_RETRIES
        }
        if (consecutiveTransientErrors > maxRetries) {
            fail(asrErrorMessage(errorCode))
            return
        }

        if (recreate) {
            recreateAsr()
        }

        val baseDelay = when (errorCode) {
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> RATE_LIMIT_RETRY_BASE_MS
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER,
            -> NETWORK_RETRY_BASE_MS
            else -> TRANSIENT_RETRY_BASE_MS
        }
        val delayMs = (baseDelay * consecutiveTransientErrors).coerceAtMost(TRANSIENT_RETRY_MAX_MS)
        scheduleAsrStart(delayMs)
    }

    private fun advanceAsrCandidate(failedRequest: AsrRequest?): Boolean {
        val current = asrCandidates.getOrNull(asrCandidateIndex)
        if (current != null && failedRequest != null && current != failedRequest) {
            return true
        }
        if (asrCandidateIndex + 1 < asrCandidates.size) {
            asrCandidateIndex++
            return true
        }
        return false
    }

    private fun scheduleAsrStart(delayMs: Long) {
        if (lifecycle != Lifecycle.READY || !desiredListening || ttsWantsFloor) return
        cancelAsrRetryTimer()
        asrState = AsrState.WAITING_RETRY
        val currentSession = sessionId
        val task = Runnable {
            asrRetryTask = null
            if (lifecycle != Lifecycle.READY || sessionId != currentSession) return@Runnable
            if (!desiredListening || ttsWantsFloor) {
                asrState = AsrState.IDLE
                setListening(false)
                return@Runnable
            }
            asrState = AsrState.IDLE
            beginAsrAttempt()
        }
        asrRetryTask = task
        platform.postDelayed(delayMs.coerceAtLeast(0L), task)
    }

    private fun scheduleAsrStartWatchdog(currentSession: Long, gen: Long, attemptId: Long) {
        cancelAsrStartWatchdog()
        val task = Runnable {
            if (!isCurrentAsrAttempt(currentSession, gen, attemptId)) return@Runnable
            activeAsrAttemptId = 0L
            activeAsrRequest = null
            asrState = AsrState.IDLE
            runCatching { asr?.cancel() }
            handleRecoverableAsrFailure(
                errorCode = SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
                recreate = true,
            )
        }
        asrStartTimeoutTask = task
        platform.postDelayed(ASR_START_TIMEOUT_MS, task)
    }

    private fun scheduleAsrResultWatchdog(currentSession: Long, gen: Long, attemptId: Long) {
        cancelAsrResultWatchdog()
        val task = Runnable {
            if (!isCurrentAsrAttempt(currentSession, gen, attemptId)) return@Runnable
            activeAsrAttemptId = 0L
            activeAsrRequest = null
            asrState = AsrState.IDLE
            runCatching { asr?.cancel() }
            handleRecoverableAsrFailure(
                errorCode = SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
                recreate = true,
            )
        }
        asrResultTimeoutTask = task
        platform.postDelayed(ASR_RESULT_TIMEOUT_MS, task)
    }

    private fun stopAsr(emitNotListening: Boolean) {
        cancelAsrTimers()
        val wasRunning = activeAsrAttemptId != 0L || asrState == AsrState.STARTING || asrState == AsrState.ACTIVE
        activeAsrAttemptId = 0L
        activeAsrRequest = null
        asrState = AsrState.IDLE
        if (wasRunning) {
            runCatching { asr?.cancel() }
        }
        if (emitNotListening) {
            setListening(false)
        }
    }

    private fun ensureAsr(): AsrHandle? {
        asr?.let { return it }
        if (!platform.isAsrAvailable()) return null
        val created = runCatching { platform.createAsr() }.getOrNull() ?: return null
        asr = created
        asrGeneration++
        return created
    }

    private fun recreateAsr() {
        val old = asr
        asr = null
        asrGeneration++
        if (old != null) {
            runCatching { old.cancel() }
            runCatching { old.destroy() }
        }
    }

    private fun isCurrentAsrAttempt(currentSession: Long, gen: Long, attemptId: Long): Boolean =
        lifecycle == Lifecycle.READY &&
            sessionId == currentSession &&
            asrGeneration == gen &&
            attemptId != 0L &&
            attemptId == activeAsrAttemptId

    // -------------------------------------------------------------------------
    // State Reporting, Failure, Teardown
    // -------------------------------------------------------------------------

    private fun setListening(active: Boolean) {
        if (lifecycle == Lifecycle.CLOSED || reportedListening == active) return
        reportedListening = active
        events.listening(active)
    }

    private fun setSpeaking(active: Boolean) {
        if (lifecycle == Lifecycle.CLOSED || reportedSpeaking == active) return
        reportedSpeaking = active
        events.speaking(active)
    }

    private fun fail(message: String) {
        if (lifecycle == Lifecycle.CLOSED) return
        val wasListening = reportedListening
        val wasSpeaking = reportedSpeaking
        teardown()
        if (wasListening) events.listening(false)
        if (wasSpeaking) events.speaking(false)
        events.failure(message)
    }

    private fun teardown() {
        lifecycle = Lifecycle.CLOSED
        sessionId++
        asrGeneration++
        activeAsrAttemptId = 0L
        activeAsrRequest = null
        asrState = AsrState.IDLE
        activeUtteranceId = null
        activeUtteranceText = null
        reportedListening = false
        reportedSpeaking = false
        speechQueue.clear()

        cancelTtsInitTimeout()
        cancelAsrTimers()
        cancelTtsWatchdogs()

        val oldAsr = asr
        asr = null
        if (oldAsr != null) {
            runCatching { oldAsr.cancel() }
            runCatching { oldAsr.destroy() }
        }

        val pendingInit = cancelPendingTtsInit
        cancelPendingTtsInit = null
        if (pendingInit != null) {
            runCatching { pendingInit() }
        }

        val oldTts = tts
        tts = null
        if (oldTts != null) {
            runCatching { oldTts.stop() }
            runCatching { oldTts.shutdown() }
        }
    }

    private fun cancelTtsInitTimeout() {
        ttsInitTimeoutTask?.let(platform::cancelCallback)
        ttsInitTimeoutTask = null
    }

    private fun cancelAsrRetryTimer() {
        asrRetryTask?.let(platform::cancelCallback)
        asrRetryTask = null
    }

    private fun cancelAsrStartWatchdog() {
        asrStartTimeoutTask?.let(platform::cancelCallback)
        asrStartTimeoutTask = null
    }

    private fun cancelAsrResultWatchdog() {
        asrResultTimeoutTask?.let(platform::cancelCallback)
        asrResultTimeoutTask = null
    }

    private fun cancelAsrWatchdogs() {
        cancelAsrStartWatchdog()
        cancelAsrResultWatchdog()
    }

    private fun cancelAsrTimers() {
        cancelAsrRetryTimer()
        cancelAsrWatchdogs()
    }

    private fun cancelTtsStartWatchdog() {
        ttsStartTimeoutTask?.let(platform::cancelCallback)
        ttsStartTimeoutTask = null
    }

    private fun cancelTtsDoneWatchdog() {
        ttsDoneTimeoutTask?.let(platform::cancelCallback)
        ttsDoneTimeoutTask = null
    }

    private fun cancelTtsWatchdogs() {
        cancelTtsStartWatchdog()
        cancelTtsDoneWatchdog()
    }

    private fun asrErrorMessage(errorCode: Int): String = when (errorCode) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Der Mikrofonzugriff für die Spracherkennung fehlt. Erlaube Purple Prompt und dem Android-Sprachdienst das Mikrofon in den App-Einstellungen."

        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
        ->
            "Die Spracherkennung unterstützt $languageLabel auf diesem Gerät nicht. Lade das Sprachpaket in den Android-Einstellungen unter Sprache → Spracherkennung herunter oder wähle eine andere Sprache."

        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_SERVER,
        ->
            "Die Android-Spracherkennung erreicht keinen Dienst. Prüfe deine Internetverbindung oder lade das Offline-Sprachpaket in den Android-Einstellungen unter Sprache → Spracherkennung herunter."

        SpeechRecognizer.ERROR_AUDIO ->
            "Das Mikrofon konnte von der Spracherkennung nicht genutzt werden. Schließe andere Audio-Apps oder prüfe dein Headset und starte das Gespräch erneut."

        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "Die Android-Spracherkennung ist dauerhaft belegt. Schließe andere Sprach-Apps und starte das Gespräch erneut."

        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
            "Der Android-Sprachdienst blockiert gerade weitere Anfragen. Lade das Offline-Sprachpaket in den Android-Einstellungen herunter oder versuche es gleich erneut."

        else ->
            "Die Android-Spracherkennung ist unerwartet abgebrochen. Prüfe den gewählten Sprachdienst in den Android-Einstellungen unter Sprache → Spracherkennung und versuche es erneut."
    }

    private fun ttsErrorMessage(errorCode: Int): String = when (errorCode) {
        TextToSpeech.ERROR_NOT_INSTALLED_YET ->
            "Die gewählte Stimme der Android-Sprachausgabe ist nicht installiert. Lade die Sprachdaten unter Android-Einstellungen → Bedienungshilfen → Sprachausgabe herunter."

        TextToSpeech.ERROR_NETWORK,
        TextToSpeech.ERROR_NETWORK_TIMEOUT,
        ->
            "Die Android-Sprachausgabe hat keine Verbindung. Prüfe dein Internet oder lade unter Android-Einstellungen → Bedienungshilfen → Sprachausgabe eine Offline-Stimme herunter."

        else ->
            "Die Android-Sprachausgabe ist fehlgeschlagen. Prüfe die gewählte Engine unter Android-Einstellungen → Bedienungshilfen → Sprachausgabe."
    }

    internal companion object {
        const val TTS_INIT_TIMEOUT_MS = 10_000L
        const val TTS_START_TIMEOUT_MS = 8_000L
        const val TTS_DONE_WATCHDOG_MIN_MS = 15_000L
        const val TTS_DONE_WATCHDOG_MARGIN_MS = 15_000L
        const val TTS_DONE_WATCHDOG_MS_PER_CHAR = 200L
        const val TTS_RESUME_DELAY_MS = 250L
        const val SUSPENDED_PLAYOUT_ASR_DEFER_MS = 50L

        const val ASR_RESTART_DELAY_MS = 150L
        const val ASR_FALLBACK_DELAY_MS = 200L
        const val ASR_START_TIMEOUT_MS = 8_000L
        const val ASR_RESULT_TIMEOUT_MS = 10_000L

        const val NORMAL_SILENCE_SESSION_MS = 2_000L
        const val NO_SPEECH_BASE_DELAY_MS = 350L
        const val NO_SPEECH_MAX_DELAY_MS = 4_000L

        const val MAX_TRANSIENT_RETRIES = 3
        const val MAX_RATE_LIMIT_RETRIES = 2
        const val TRANSIENT_RETRY_BASE_MS = 500L
        const val NETWORK_RETRY_BASE_MS = 1_000L
        const val RATE_LIMIT_RETRY_BASE_MS = 1_500L
        const val TRANSIENT_RETRY_MAX_MS = 4_000L

        const val DEFAULT_MAX_TTS_LENGTH = 3_900
        const val MIN_TTS_CHUNK_LENGTH = 200
        const val MAX_TTS_CHUNK_LENGTH = 3_900

        const val MSG_ASR_UNAVAILABLE =
            "Keine Android-Spracherkennung gefunden. Aktiviere oder installiere in den Android-Einstellungen unter System → Sprache → Spracherkennung einen Sprachdienst."
        const val MSG_TTS_INIT_FAILED =
            "Die Android-Sprachausgabe konnte nicht gestartet werden. Prüfe in den Android-Einstellungen unter Bedienungshilfen → Sprachausgabe, ob eine Sprachausgabe-Engine aktiv ist."
        const val MSG_TTS_TIMEOUT =
            "Die Android-Sprachausgabe antwortet nicht. Prüfe in den Android-Einstellungen unter Bedienungshilfen → Sprachausgabe die gewählte Engine und starte das Gespräch erneut."
        const val MSG_TTS_MISSING_DATA =
            "Keine Sprachdaten für die Android-Sprachausgabe gefunden. Lade unter Android-Einstellungen → Bedienungshilfen → Sprachausgabe die Sprachdaten (z. B. Deutsch) herunter."
    }
}

internal data class LanguagePlan(
    val asrTags: List<String>,
    val ttsLocales: List<Locale>,
    val allowProviderDefaultAsr: Boolean,
)

private val defaultRegionByLanguage = mapOf(
    "de" to "DE",
    "en" to "US",
    "fr" to "FR",
    "es" to "ES",
    "it" to "IT",
    "nl" to "NL",
    "pt" to "PT",
    "pl" to "PL",
    "tr" to "TR",
    "hi" to "IN",
    "ja" to "JP",
    "ko" to "KR",
)

internal fun resolveLanguagePlan(code: String, deviceLocale: Locale): LanguagePlan {
    val trimmed = code.trim()
    if (trimmed.equals("auto", ignoreCase = true) || trimmed.isEmpty()) {
        val device = enrichLocale(deviceLocale) ?: Locale.GERMANY
        val asrTags = linkedSetOf(canonicalTag(device))
        val ttsLocales = linkedSetOf(device)
        if (device.country.isNotBlank()) ttsLocales.add(localeOf(device.language))
        if (!device.language.equals("de", ignoreCase = true)) {
            ttsLocales.add(Locale.GERMANY)
            ttsLocales.add(Locale.GERMAN)
        }
        return LanguagePlan(
            asrTags = asrTags.toList(),
            ttsLocales = ttsLocales.toList(),
            allowProviderDefaultAsr = true,
        )
    }

    val normalized = trimmed.replace('_', '-')
    val parts = normalized.split('-').filter { it.isNotBlank() }
    val lang = parts.firstOrNull()?.lowercase(Locale.ROOT).orEmpty()
    val explicitRegion = parts.getOrNull(1)?.uppercase(Locale.ROOT).orEmpty()

    val primary = when {
        explicitRegion.isNotBlank() -> localeOf(lang, explicitRegion)
        deviceLocale.language.equals(lang, ignoreCase = true) && deviceLocale.country.isNotBlank() && lang != "de" ->
            localeOf(lang, deviceLocale.country.uppercase(Locale.ROOT))
        else -> localeOf(lang, defaultRegionByLanguage[lang].orEmpty())
    }.takeIf { it.language.isNotBlank() } ?: Locale.GERMANY

    val baseRegional = defaultRegionByLanguage[primary.language]?.let { localeOf(primary.language, it) }

    val asrTags = linkedSetOf(canonicalTag(primary))
    if (baseRegional != null) asrTags.add(canonicalTag(baseRegional))

    val ttsLocales = linkedSetOf(primary)
    if (baseRegional != null) ttsLocales.add(baseRegional)
    if (primary.language.isNotBlank()) ttsLocales.add(localeOf(primary.language))

    return LanguagePlan(
        asrTags = asrTags.toList(),
        ttsLocales = ttsLocales.toList(),
        allowProviderDefaultAsr = false,
    )
}

internal fun buildAsrCandidates(plan: LanguagePlan, onDeviceOnly: Boolean): List<AsrRequest> {
    val out = linkedSetOf<AsrRequest>()
    for (tag in plan.asrTags) {
        out.add(AsrRequest(languageTag = tag, preferOffline = true))
    }
    if (!onDeviceOnly) {
        for (tag in plan.asrTags) {
            out.add(AsrRequest(languageTag = tag, preferOffline = false))
        }
        if (plan.allowProviderDefaultAsr) {
            out.add(AsrRequest(languageTag = null, preferOffline = false))
        }
    }
    return out.toList()
}

internal fun refineAsrCandidates(
    plan: LanguagePlan,
    support: AsrSupport,
    onDeviceOnly: Boolean,
): List<AsrRequest> {
    val installed = support.installedOnDeviceLanguages.filter { it.isNotBlank() }
    val online = support.onlineLanguages.filter { it.isNotBlank() }
    if (installed.isEmpty() && online.isEmpty()) {
        return buildAsrCandidates(plan, onDeviceOnly)
    }

    val out = linkedSetOf<AsrRequest>()

    // 1. Prefer installed offline matching exact requested tag, then same base language.
    for (wanted in plan.asrTags) {
        installed.firstOrNull { sameTag(it, wanted) }?.let {
            out.add(AsrRequest(languageTag = it, preferOffline = true))
        }
    }
    val primaryLanguage = plan.ttsLocales.firstOrNull()?.language.orEmpty()
    if (primaryLanguage.isNotBlank()) {
        installed.firstOrNull { baseLanguage(it).equals(primaryLanguage, ignoreCase = true) }?.let {
            out.add(AsrRequest(languageTag = it, preferOffline = true))
        }
    }

    // 2. Functional online fallback when not restricted to an on-device-only recognizer.
    if (!onDeviceOnly) {
        for (wanted in plan.asrTags) {
            val matchedOnline = online.firstOrNull { sameTag(it, wanted) }
            if (matchedOnline != null) {
                out.add(AsrRequest(languageTag = matchedOnline, preferOffline = false))
            }
        }
        if (primaryLanguage.isNotBlank()) {
            online.firstOrNull { baseLanguage(it).equals(primaryLanguage, ignoreCase = true) }?.let {
                out.add(AsrRequest(languageTag = it, preferOffline = false))
            }
        }
        for (wanted in plan.asrTags) {
            out.add(AsrRequest(languageTag = wanted, preferOffline = false))
        }
        if (plan.allowProviderDefaultAsr) {
            out.add(AsrRequest(languageTag = null, preferOffline = false))
        }
    }

    // Keep standard offline candidates as a final fallback if nothing matched (e.g. incomplete list).
    if (out.isEmpty()) {
        return buildAsrCandidates(plan, onDeviceOnly)
    }
    return out.toList()
}

/**
 * Ranks installed TTS voices: exact requested locale offline > same language offline >
 * exact requested locale online > same language online. Voices marked notInstalled are excluded.
 */
internal fun rankTargetTtsVoices(
    voices: List<TtsVoiceOption>,
    targetLocales: List<Locale>,
    defaultVoiceName: String?,
): List<TtsVoiceOption> {
    val primaryLang = targetLocales.firstOrNull()?.language.orEmpty()
    return voices
        .asSequence()
        .filter { !it.notInstalled && it.locale.language.isNotBlank() }
        .mapNotNull { voice ->
            val exactIndex = targetLocales.indexOfFirst { sameLocale(it, voice.locale) }
            val sameLang = primaryLang.isNotBlank() && voice.locale.language.equals(primaryLang, ignoreCase = true)
            if (exactIndex < 0 && !sameLang) return@mapNotNull null
            val tier = when {
                exactIndex >= 0 && !voice.networkRequired -> 0
                sameLang && !voice.networkRequired -> 1
                exactIndex >= 0 -> 2
                else -> 3
            }
            RankedVoice(
                voice = voice,
                tier = tier,
                localeOrder = if (exactIndex >= 0) exactIndex else Int.MAX_VALUE,
                isDefault = voice.name == defaultVoiceName,
            )
        }
        .sortedWith(voiceComparator)
        .map { it.voice }
        .toList()
}

/**
 * Ranks fallback TTS voices when the requested language is unavailable: device locale offline >
 * device locale online > default voice > any installed offline voice > any installed voice.
 */
internal fun rankFallbackTtsVoices(
    voices: List<TtsVoiceOption>,
    deviceLocale: Locale,
    defaultVoiceName: String?,
): List<TtsVoiceOption> =
    voices
        .asSequence()
        .filter { !it.notInstalled }
        .map { voice ->
            val exactDevice = sameLocale(deviceLocale, voice.locale)
            val sameDeviceLang = deviceLocale.language.isNotBlank() &&
                voice.locale.language.equals(deviceLocale.language, ignoreCase = true)
            val isDefault = voice.name == defaultVoiceName
            val tier = when {
                exactDevice && !voice.networkRequired -> 0
                sameDeviceLang && !voice.networkRequired -> 1
                isDefault && !voice.networkRequired -> 2
                !voice.networkRequired -> 3
                exactDevice -> 4
                sameDeviceLang -> 5
                isDefault -> 6
                else -> 7
            }
            RankedVoice(voice = voice, tier = tier, localeOrder = 0, isDefault = isDefault)
        }
        .sortedWith(voiceComparator)
        .map { it.voice }
        .toList()

private data class RankedVoice(
    val voice: TtsVoiceOption,
    val tier: Int,
    val localeOrder: Int,
    val isDefault: Boolean,
)

private val voiceComparator = compareBy<RankedVoice>(
    { it.tier },
    { it.localeOrder },
    { -it.voice.quality },
    { it.voice.latency },
    { if (it.isDefault) 0 else 1 },
    { it.voice.name },
)

internal fun speechRateFor(pace: String): Float = when (pace) {
    "slow" -> 0.85f
    "fast" -> 1.2f
    else -> 1.0f
}

internal fun speechPitchFor(pitch: String): Float = when (pitch) {
    "low" -> 0.88f
    "high" -> 1.12f
    else -> 1.0f
}

internal fun normalizeRmsDb(rmsdB: Float): Float {
    if (!rmsdB.isFinite()) return 0f
    return ((rmsdB - RMS_MIN_DB) / (RMS_MAX_DB - RMS_MIN_DB)).coerceIn(0f, 1f)
}

internal fun splitForTts(text: String, maxLength: Int): List<String> {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return emptyList()
    val limit = maxLength.coerceAtLeast(1)
    if (trimmed.length <= limit) return listOf(trimmed)

    val chunks = ArrayList<String>()
    var start = 0
    while (start < trimmed.length) {
        while (start < trimmed.length && trimmed[start].isWhitespace()) start++
        if (start >= trimmed.length) break

        val remaining = trimmed.length - start
        if (remaining <= limit) {
            val tail = trimmed.substring(start).trim()
            if (tail.isNotEmpty()) chunks.add(tail)
            break
        }

        val endBound = start + limit
        val minPreferred = start + (limit / 2)
        var splitAt = -1

        // Prefer paragraph/newline or sentence-ending punctuation followed by whitespace.
        for (i in endBound - 1 downTo minPreferred) {
            val ch = trimmed[i]
            if (ch == '\n' || (ch in ".!?;:" && (i + 1 >= trimmed.length || trimmed[i + 1].isWhitespace()))) {
                splitAt = i + 1
                break
            }
        }
        // Fallback to any whitespace boundary.
        if (splitAt <= start) {
            for (i in endBound downTo start + 1) {
                if (i < trimmed.length && trimmed[i].isWhitespace()) {
                    splitAt = i
                    break
                }
            }
        }
        // Hard cut while keeping UTF-16 surrogate pairs intact.
        if (splitAt <= start) {
            splitAt = endBound
            if (splitAt > start + 1 && Character.isHighSurrogate(trimmed[splitAt - 1])) {
                splitAt--
            }
        }

        val piece = trimmed.substring(start, splitAt).trim()
        if (piece.isNotEmpty()) chunks.add(piece)
        start = splitAt
    }
    return chunks
}

private fun localeOf(language: String, region: String = ""): Locale =
    if (region.isNotBlank()) Locale.forLanguageTag("$language-$region")
    else Locale.forLanguageTag(language)

private fun enrichLocale(locale: Locale): Locale? {
    val lang = locale.language.lowercase(Locale.ROOT)
    if (lang.isBlank()) return null
    val region = locale.country.uppercase(Locale.ROOT).ifBlank { defaultRegionByLanguage[lang].orEmpty() }
    return localeOf(lang, region)
}

private fun canonicalTag(locale: Locale): String =
    if (locale.country.isNotBlank()) "${locale.language.lowercase(Locale.ROOT)}-${locale.country.uppercase(Locale.ROOT)}"
    else locale.language.lowercase(Locale.ROOT)

private fun sameTag(a: String, b: String): Boolean =
    a.replace('_', '-').equals(b.replace('_', '-'), ignoreCase = true)

private fun baseLanguage(tag: String): String =
    tag.replace('_', '-').substringBefore('-').lowercase(Locale.ROOT)

private fun sameLocale(a: Locale, b: Locale): Boolean {
    if (!a.language.equals(b.language, ignoreCase = true)) return false
    if (a.country.isBlank() && b.country.isBlank()) return true
    return a.country.equals(b.country, ignoreCase = true)
}

private const val RMS_MIN_DB = -2f
private const val RMS_MAX_DB = 10f
