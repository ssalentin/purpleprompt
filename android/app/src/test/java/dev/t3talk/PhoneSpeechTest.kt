package dev.t3talk

import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class PhoneSpeechTest {

    private class RecordingEvents : PhoneEvents {
        var readyCount = 0
        val inputs = mutableListOf<String>()
        val listeningStates = mutableListOf<Boolean>()
        val speakingStates = mutableListOf<Boolean>()
        val levels = mutableListOf<Float>()
        val failures = mutableListOf<String>()

        var onReadyAction: (() -> Unit)? = null
        var onInputAction: ((String) -> Unit)? = null
        var onFailureAction: ((String) -> Unit)? = null

        override fun ready() {
            readyCount++
            onReadyAction?.invoke()
        }

        override fun input(text: String) {
            inputs.add(text)
            onInputAction?.invoke(text)
        }

        override fun listening(active: Boolean) {
            listeningStates.add(active)
        }

        override fun speaking(active: Boolean) {
            speakingStates.add(active)
        }

        override fun level(value: Float) {
            levels.add(value)
        }

        override fun failure(message: String) {
            failures.add(message)
            onFailureAction?.invoke(message)
        }
    }

    private class FakeAsrHandle(
        override val onDeviceOnly: Boolean = false,
    ) : AsrHandle {
        val requests = mutableListOf<AsrRequest>()
        val callbacksHistory = mutableListOf<AsrCallbacks>()
        var latestCallbacks: AsrCallbacks? = null
        var cancelCount = 0
        var destroyCount = 0
        var throwOnStart: Throwable? = null

        var pendingSupportResult: ((AsrSupport) -> Unit)? = null
        var pendingSupportError: ((Int) -> Unit)? = null
        var supportProbeRequests = mutableListOf<AsrRequest>()

        override fun checkSupport(
            request: AsrRequest,
            onResult: (AsrSupport) -> Unit,
            onError: (Int) -> Unit,
        ) {
            supportProbeRequests.add(request)
            pendingSupportResult = onResult
            pendingSupportError = onError
        }

        override fun startListening(request: AsrRequest, callbacks: AsrCallbacks) {
            requests.add(request)
            callbacksHistory.add(callbacks)
            latestCallbacks = callbacks
            throwOnStart?.let { throw it }
        }

        override fun cancel() {
            cancelCount++
        }

        override fun destroy() {
            destroyCount++
        }
    }

    private class FakeTtsHandle(
        override val maxSpeechInputLength: Int = 3900,
    ) : TtsHandle {
        var configureOutcome = TtsConfigOutcome.READY
        var configuredTargetLocales: List<Locale>? = null
        var configuredDeviceLocale: Locale? = null
        var configuredRate: Float? = null
        var configuredPitch: Float? = null

        data class Spoken(val text: String, val utteranceId: String, val callbacks: TtsCallbacks)
        val spoken = mutableListOf<Spoken>()
        var acceptSpeak = true
        var stopCount = 0
        var shutdownCount = 0

        override fun configure(
            targetLocales: List<Locale>,
            deviceLocale: Locale,
            speechRate: Float,
            pitch: Float,
        ): TtsConfigOutcome {
            configuredTargetLocales = targetLocales
            configuredDeviceLocale = deviceLocale
            configuredRate = speechRate
            configuredPitch = pitch
            return configureOutcome
        }

        override fun speak(text: String, utteranceId: String, callbacks: TtsCallbacks): Boolean {
            if (!acceptSpeak) return false
            spoken.add(Spoken(text, utteranceId, callbacks))
            return true
        }

        override fun stop() {
            stopCount++
        }

        override fun shutdown() {
            shutdownCount++
        }
    }

    private class FakePlatform(
        var locale: Locale = Locale.GERMANY,
    ) : PhoneSpeechPlatform {
        var nowMs = 1_000L
        var asrAvailable = true
        var asrOnDeviceOnly = false
        var createAsrReturnsNull = false
        val createdAsrs = mutableListOf<FakeAsrHandle>()
        val latestAsr: FakeAsrHandle get() = createdAsrs.last()

        var pendingTtsInit: ((TtsHandle?) -> Unit)? = null
        var pendingTtsInitCancelCount = 0
        var initTtsThrows = false
        var autoInitTts: FakeTtsHandle? = null

        data class Scheduled(val runAtMs: Long, val delayMs: Long, val task: Runnable)
        val timers = mutableListOf<Scheduled>()

        override fun defaultLocale(): Locale = locale
        override fun uptimeMillis(): Long = nowMs

        override fun postDelayed(delayMs: Long, task: Runnable) {
            timers.add(Scheduled(nowMs + delayMs, delayMs, task))
            timers.sortBy { it.runAtMs }
        }

        override fun cancelCallback(task: Runnable) {
            timers.removeAll { it.task === task }
        }

        override fun isAsrAvailable(): Boolean = asrAvailable

        override fun createAsr(): AsrHandle? {
            if (createAsrReturnsNull) return null
            return FakeAsrHandle(onDeviceOnly = asrOnDeviceOnly).also { createdAsrs.add(it) }
        }

        override fun initTts(onResult: (TtsHandle?) -> Unit): () -> Unit {
            if (initTtsThrows) throw RuntimeException("TTS constructor failed")
            val immediate = autoInitTts
            if (immediate != null) {
                onResult(immediate)
                return { pendingTtsInitCancelCount++ }
            }
            pendingTtsInit = onResult
            return {
                pendingTtsInit = null
                pendingTtsInitCancelCount++
            }
        }

        fun completeTtsInit(handle: TtsHandle?) {
            val cb = pendingTtsInit ?: error("No pending TTS init")
            pendingTtsInit = null
            cb(handle)
        }

        fun advanceBy(ms: Long) {
            val target = nowMs + ms
            while (true) {
                val next = timers.firstOrNull { it.runAtMs <= target } ?: break
                timers.remove(next)
                nowMs = next.runAtMs
                next.task.run()
            }
            nowMs = target
        }
    }

    private fun newEngine(
        speech: Speech = Speech(),
        platform: FakePlatform = FakePlatform(),
        events: RecordingEvents = RecordingEvents(),
    ): Triple<PhoneSpeech, FakePlatform, RecordingEvents> {
        val engine = PhoneSpeech(PhoneSpeechController(speech, events, platform))
        return Triple(engine, platform, events)
    }

    @Test
    fun startInitializesEnginesAppliesSpeechSettingsAndEmitsReadyOnce() {
        val speech = Speech(language = "de-AT", pace = "fast", pitch = "low")
        val (engine, platform, events) = newEngine(speech = speech)
        val tts = FakeTtsHandle()

        engine.start()
        engine.start() // Idempotent
        assertEquals(0, events.readyCount)
        assertEquals(1, platform.createdAsrs.size)

        platform.completeTtsInit(tts)
        assertEquals(1, events.readyCount)
        assertEquals(listOf(Locale.forLanguageTag("de-AT"), Locale.GERMANY, Locale.GERMAN), tts.configuredTargetLocales)
        assertEquals(1.2f, tts.configuredRate!!, 0.0001f)
        assertEquals(0.88f, tts.configuredPitch!!, 0.0001f)
        assertTrue(platform.latestAsr.requests.isEmpty())

        engine.start() // Still idempotent after ready
        assertEquals(1, events.readyCount)
    }

    @Test
    fun preReadyListenFalsePreventsListeningOnReady() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()

        engine.start()
        engine.listen(true)
        engine.listen(false)
        platform.completeTtsInit(tts)

        assertEquals(1, events.readyCount)
        assertTrue(platform.latestAsr.requests.isEmpty())
        assertTrue(events.listeningStates.isEmpty())
    }

    @Test
    fun readyCallbackCanIssueListenTrueAndSpeakInEitherOrderWithoutAsrChurn() {
        for (listenFirst in listOf(true, false)) {
            val (engine, platform, events) = newEngine()
            val tts = FakeTtsHandle()

            events.onReadyAction = {
                if (listenFirst) {
                    engine.listen(true)
                    engine.speak("Hallo, wie kann ich helfen?")
                } else {
                    engine.speak("Hallo, wie kann ich helfen?")
                    engine.listen(true)
                }
            }

            engine.start()
            platform.completeTtsInit(tts)

            // ASR must NOT have been started before greeting TTS finishes.
            assertEquals("listenFirst=$listenFirst", 0, platform.latestAsr.requests.size)
            assertEquals("listenFirst=$listenFirst", 1, tts.spoken.size)
            assertEquals("Hallo, wie kann ich helfen?", tts.spoken[0].text)
            assertTrue("speaking must wait for actual TTS onStart", events.speakingStates.isEmpty())

            val u = tts.spoken[0]
            u.callbacks.onStart(u.utteranceId)
            assertEquals(listOf(true), events.speakingStates)

            u.callbacks.onDone(u.utteranceId)
            assertEquals(listOf(true, false), events.speakingStates)

            // Echo-guard window keeps mic closed briefly after TTS audio finishes.
            platform.advanceBy(PhoneSpeechController.TTS_RESUME_DELAY_MS - 1)
            assertEquals(0, platform.latestAsr.requests.size)

            platform.advanceBy(1)
            assertEquals(1, platform.latestAsr.requests.size)
            assertEquals(AsrRequest("de-DE", preferOffline = true), platform.latestAsr.requests[0])

            platform.latestAsr.latestCallbacks!!.onReadyForSpeech()
            assertEquals(listOf(true), events.listeningStates)
        }
    }

    @Test
    fun continuousRecognitionDeliversFinalNonBlankOnceAndRestartsUntilMuted() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()

        events.onReadyAction = { engine.listen(true) }
        engine.start()
        platform.completeTtsInit(tts)

        assertEquals(1, platform.latestAsr.requests.size)
        val cb1 = platform.latestAsr.latestCallbacks!!
        cb1.onReadyForSpeech()
        assertEquals(listOf(true), events.listeningStates)

        // Blank result must not emit input(), and must retry after bounded delay.
        platform.advanceBy(2_500)
        cb1.onResults(listOf("   ", ""))
        assertTrue(events.inputs.isEmpty())
        assertEquals(1, platform.latestAsr.requests.size)
        platform.advanceBy(PhoneSpeechController.NO_SPEECH_BASE_DELAY_MS)
        assertEquals(2, platform.latestAsr.requests.size)

        // Valid final transcript emits once; duplicate onResults & trailing error on same attempt ignored.
        val cb2 = platform.latestAsr.latestCallbacks!!
        cb2.onReadyForSpeech()
        cb2.onResults(listOf("  Zeig mir den Build-Status  ", "zweite Wahl"))
        cb2.onResults(listOf("Duplikat"))
        cb2.onError(SpeechRecognizer.ERROR_NO_MATCH)

        assertEquals(listOf("Zeig mir den Build-Status"), events.inputs)
        assertEquals(listOf(true), events.listeningStates) // No flicker across seamless restart

        // Automatically drives next listening cycle while listen(true).
        platform.advanceBy(PhoneSpeechController.ASR_RESTART_DELAY_MS)
        assertEquals(3, platform.latestAsr.requests.size)

        // Second user utterance in same continuous call; parent mutes inside input().
        events.onInputAction = { engine.listen(false) }
        val cb3 = platform.latestAsr.latestCallbacks!!
        cb3.onReadyForSpeech()
        cb3.onResults(listOf("Tschüss"))

        assertEquals(listOf("Zeig mir den Build-Status", "Tschüss"), events.inputs)
        assertEquals(listOf(true, false), events.listeningStates)

        platform.advanceBy(5_000)
        assertEquals(3, platform.latestAsr.requests.size)
    }

    @Test
    fun onRmsChangedScalesIntoZeroToOneAndIsSuppressedWhenMutedOrSpeaking() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        engine.start()
        platform.completeTtsInit(tts)
        engine.listen(true)

        val cb = platform.latestAsr.latestCallbacks!!
        cb.onReadyForSpeech()
        cb.onRmsChanged(-10f)
        cb.onRmsChanged(-2f)
        cb.onRmsChanged(4f)
        cb.onRmsChanged(10f)
        cb.onRmsChanged(25f)
        cb.onRmsChanged(Float.NaN)
        cb.onRmsChanged(Float.POSITIVE_INFINITY)

        assertEquals(7, events.levels.size)
        assertEquals(0f, events.levels[0], 0.0001f)
        assertEquals(0f, events.levels[1], 0.0001f)
        assertEquals(0.5f, events.levels[2], 0.0001f)
        assertEquals(1f, events.levels[3], 0.0001f)
        assertEquals(1f, events.levels[4], 0.0001f)
        assertEquals(0f, events.levels[5], 0.0001f)
        assertEquals(0f, events.levels[6], 0.0001f)

        // Speaking pauses ASR; stale RMS callbacks from cancelled recognizer are dropped.
        engine.speak("Ich antworte jetzt.")
        cb.onRmsChanged(9f)
        assertEquals(7, events.levels.size)

        // Muting also suppresses RMS.
        val u = tts.spoken[0]
        u.callbacks.onStart(u.utteranceId)
        u.callbacks.onDone(u.utteranceId)
        platform.advanceBy(PhoneSpeechController.TTS_RESUME_DELAY_MS)
        val cb2 = platform.latestAsr.latestCallbacks!!
        cb2.onReadyForSpeech()
        engine.listen(false)
        cb2.onRmsChanged(8f)
        assertEquals(7, events.levels.size)
    }

    @Test
    fun halfDuplexPausesAsrForSequentialTtsQueueAndIgnoresBlankSpeak() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        engine.start()
        platform.completeTtsInit(tts)
        engine.listen(true)

        val cb1 = platform.latestAsr.latestCallbacks!!
        cb1.onReadyForSpeech()
        assertEquals(listOf(true), events.listeningStates)

        // Blank speak is a no-op and must not disturb ASR.
        engine.speak("   \n\t ")
        assertEquals(0, platform.latestAsr.cancelCount)
        assertTrue(tts.spoken.isEmpty())

        // Queue three utterances back-to-back.
        engine.speak("Erste Antwort.")
        engine.speak("Zweite Antwort.")
        engine.speak("Dritte Antwort.")

        // ASR is cancelled immediately; only first utterance sent to Android TTS so far.
        assertEquals(1, platform.latestAsr.cancelCount)
        assertEquals(listOf(true, false), events.listeningStates)
        assertEquals(1, tts.spoken.size)
        assertEquals("Erste Antwort.", tts.spoken[0].text)
        assertTrue(events.speakingStates.isEmpty())

        // Stale results from paused ASR must never transcribe TTS self-audio.
        cb1.onResults(listOf("Erste Antwort"))
        assertTrue(events.inputs.isEmpty())

        // Actual playback starts -> speaking(true).
        tts.spoken[0].callbacks.onStart(tts.spoken[0].utteranceId)
        assertEquals(listOf(true), events.speakingStates)

        // First finishes -> second starts seamlessly without speaking flicker or mic reopen.
        tts.spoken[0].callbacks.onDone(tts.spoken[0].utteranceId)
        assertEquals(2, tts.spoken.size)
        assertEquals("Zweite Antwort.", tts.spoken[1].text)
        assertEquals(listOf(true), events.speakingStates)
        assertEquals(1, platform.latestAsr.requests.size)

        tts.spoken[1].callbacks.onStart(tts.spoken[1].utteranceId)
        tts.spoken[1].callbacks.onDone(tts.spoken[1].utteranceId)
        assertEquals(3, tts.spoken.size)
        assertEquals("Dritte Antwort.", tts.spoken[2].text)

        tts.spoken[2].callbacks.onStart(tts.spoken[2].utteranceId)
        tts.spoken[2].callbacks.onDone(tts.spoken[2].utteranceId)
        assertEquals(listOf(true, false), events.speakingStates)

        // Another speak arriving during the 250ms echo guard preempts ASR resume.
        platform.advanceBy(100)
        assertEquals(1, platform.latestAsr.requests.size)
        engine.speak("Noch ein Hinweis.")
        assertEquals(4, tts.spoken.size)
        platform.advanceBy(500)
        assertEquals(1, platform.latestAsr.requests.size) // Still no ASR reopen while speaking

        tts.spoken[3].callbacks.onStart(tts.spoken[3].utteranceId)
        assertEquals(listOf(true, false, true), events.speakingStates)
        tts.spoken[3].callbacks.onDone(tts.spoken[3].utteranceId)
        assertEquals(listOf(true, false, true, false), events.speakingStates)

        // After echo guard, ASR resumes automatically.
        platform.advanceBy(PhoneSpeechController.TTS_RESUME_DELAY_MS)
        assertEquals(2, platform.latestAsr.requests.size)
        platform.latestAsr.latestCallbacks!!.onReadyForSpeech()
        assertEquals(listOf(true, false, true), events.listeningStates)
    }

    @Test
    fun muteDuringTtsKeepsTtsPlayingAndDoesNotResumeAsrAfterward() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        engine.start()
        platform.completeTtsInit(tts)
        engine.listen(true)
        platform.latestAsr.latestCallbacks!!.onReadyForSpeech()

        engine.speak("Antwort läuft weiter.")
        val u = tts.spoken[0]
        u.callbacks.onStart(u.utteranceId)
        assertEquals(listOf(true), events.speakingStates)

        // User mutes while T3 is speaking -> TTS must continue.
        engine.listen(false)
        assertEquals(0, tts.stopCount)
        assertEquals(listOf(true), events.speakingStates)

        u.callbacks.onDone(u.utteranceId)
        assertEquals(listOf(true, false), events.speakingStates)

        // Still muted -> ASR must NOT auto-resume.
        platform.advanceBy(5_000)
        assertEquals(1, platform.latestAsr.requests.size)

        // Unmuting later starts ASR immediately.
        engine.listen(true)
        assertEquals(2, platform.latestAsr.requests.size)
    }

    @Test
    fun playoutFalseForMapsSuspendsActiveAndQueuedTtsUntilPlayoutTrue() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        engine.start()
        platform.completeTtsInit(tts)
        engine.listen(true)
        platform.latestAsr.latestCallbacks!!.onReadyForSpeech()

        engine.speak("Erster Satz.")
        engine.speak("Zweiter Satz.")
        val firstAttempt = tts.spoken[0]
        firstAttempt.callbacks.onStart(firstAttempt.utteranceId)
        assertEquals(listOf(true), events.speakingStates)

        // Google Maps grabs transient focus: parent mutes capture and suspends playout.
        engine.listen(false)
        engine.playout(false)
        engine.playout(false) // Idempotent

        assertEquals(1, tts.stopCount)
        assertEquals(listOf(true, false), events.speakingStates)

        // Delayed stop/error callback for interrupted utterance must be ignored cleanly.
        firstAttempt.callbacks.onStop(firstAttempt.utteranceId, true)
        firstAttempt.callbacks.onError(firstAttempt.utteranceId, TextToSpeech.ERROR)
        assertTrue(events.failures.isEmpty())

        // New speech arriving while Maps is announcing stays queued without touching TTS.
        engine.speak("Dritter Satz.")
        assertEquals(1, tts.spoken.size)
        assertEquals(listOf(true, false), events.speakingStates)

        // Maps ends: parent calls listen(true) just before playout(true) (same turn as LiveCall).
        engine.listen(true)
        assertEquals(1, platform.latestAsr.requests.size) // Deferred, no ASR churn!
        engine.playout(true)

        // Suspended output replays in order: Erster -> Zweiter -> Dritter.
        assertEquals(2, tts.spoken.size)
        assertEquals("Erster Satz.", tts.spoken[1].text)
        tts.spoken[1].callbacks.onStart(tts.spoken[1].utteranceId)
        assertEquals(listOf(true, false, true), events.speakingStates)
        tts.spoken[1].callbacks.onDone(tts.spoken[1].utteranceId)

        assertEquals(3, tts.spoken.size)
        assertEquals("Zweiter Satz.", tts.spoken[2].text)
        tts.spoken[2].callbacks.onStart(tts.spoken[2].utteranceId)
        tts.spoken[2].callbacks.onDone(tts.spoken[2].utteranceId)

        assertEquals(4, tts.spoken.size)
        assertEquals("Dritter Satz.", tts.spoken[3].text)
        tts.spoken[3].callbacks.onStart(tts.spoken[3].utteranceId)
        tts.spoken[3].callbacks.onDone(tts.spoken[3].utteranceId)
        assertEquals(listOf(true, false, true, false), events.speakingStates)

        // Finally ASR resumes after echo guard.
        platform.advanceBy(PhoneSpeechController.TTS_RESUME_DELAY_MS)
        assertEquals(2, platform.latestAsr.requests.size)
    }

    @Test
    fun noBusyLoopOnNoSpeechErrorsUsesBoundedExponentialBackoffWhenRapid() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        engine.start()
        platform.completeTtsInit(tts)
        engine.listen(true)

        // Normal long silence timeout (>= 2s) uses small bounded base delay (350ms), never fails.
        platform.advanceBy(4_000)
        platform.latestAsr.latestCallbacks!!.onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        assertEquals(1, platform.latestAsr.requests.size)
        assertEquals(PhoneSpeechController.NO_SPEECH_BASE_DELAY_MS, platform.timers.first().delayMs)
        platform.advanceBy(PhoneSpeechController.NO_SPEECH_BASE_DELAY_MS)
        assertEquals(2, platform.latestAsr.requests.size)

        // Rapid consecutive ERROR_NO_MATCH (< 2s) must back off exponentially and cap at 4000ms.
        val expectedDelays = listOf(350L, 700L, 1400L, 2800L, 4000L, 4000L)
        for (expected in expectedDelays) {
            platform.advanceBy(50)
            platform.latestAsr.latestCallbacks!!.onError(SpeechRecognizer.ERROR_NO_MATCH)
            val delay = platform.timers.first().delayMs
            assertEquals(expected, delay)
            platform.advanceBy(delay)
        }
        assertTrue(events.failures.isEmpty())

        // Successful speech resets backoff.
        platform.latestAsr.latestCallbacks!!.onResults(listOf("Alles klar"))
        platform.advanceBy(PhoneSpeechController.ASR_RESTART_DELAY_MS)
        platform.advanceBy(50)
        platform.latestAsr.latestCallbacks!!.onError(SpeechRecognizer.ERROR_NO_MATCH)
        assertEquals(350L, platform.timers.first().delayMs)
    }

    @Test
    fun offlineAsrFallsBackToOnlineAndBaseLanguageThenFailsWithLocalizedPrompt() {
        val (engine, platform, events) = newEngine(speech = Speech(language = "de-AT"))
        val tts = FakeTtsHandle()
        engine.start()
        platform.completeTtsInit(tts)
        engine.listen(true)

        val expectedOrder = listOf(
            AsrRequest("de-AT", preferOffline = true),
            AsrRequest("de-DE", preferOffline = true),
            AsrRequest("de-AT", preferOffline = false),
            AsrRequest("de-DE", preferOffline = false),
        )
        for (i in expectedOrder.indices) {
            assertEquals(expectedOrder[i], platform.latestAsr.requests[i])
            platform.latestAsr.latestCallbacks!!.onError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
            if (i < expectedOrder.lastIndex) {
                assertTrue(events.failures.isEmpty())
                platform.advanceBy(PhoneSpeechController.ASR_FALLBACK_DELAY_MS)
            }
        }

        assertEquals(1, events.failures.size)
        assertTrue(events.failures[0].contains("Sprachpaket"))
        assertTrue(events.failures[0].contains("Android-Einstellungen"))
    }

    @Test
    fun supportProbeRefinesOfflinePreferenceEvenWhileFirstAttemptIsInFlight() {
        val (engine, platform, events) = newEngine(speech = Speech(language = "de"))
        val tts = FakeTtsHandle()
        engine.start()
        val asr = platform.latestAsr
        platform.completeTtsInit(tts)
        engine.listen(true)

        // First attempt launched optimistically with preferOffline=true before probe returned.
        assertEquals(AsrRequest("de-DE", preferOffline = true), asr.requests[0])

        // Probe reports de-DE is ONLY available online (not installed on-device).
        asr.pendingSupportResult!!.invoke(
            AsrSupport(
                installedOnDeviceLanguages = listOf("en-US"),
                onlineLanguages = listOf("de-DE", "en-US"),
            ),
        )

        // First attempt fails with ERROR_LANGUAGE_UNAVAILABLE -> must fall back to online de-DE!
        asr.latestCallbacks!!.onError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
        assertTrue(events.failures.isEmpty())
        platform.advanceBy(PhoneSpeechController.ASR_FALLBACK_DELAY_MS)
        assertEquals(AsrRequest("de-DE", preferOffline = false), asr.requests[1])

        asr.latestCallbacks!!.onResults(listOf("Funktioniert online"))
        assertEquals(listOf("Funktioniert online"), events.inputs)
    }

    @Test
    fun recoverableAsrErrorsRecreateRecognizerAndFailWithLocalizedFixPromptWhenPersistent() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        engine.start()
        platform.completeTtsInit(tts)
        engine.listen(true)
        platform.latestAsr.latestCallbacks!!.onReadyForSpeech()
        assertEquals(listOf(true), events.listeningStates)

        // Repeated ERROR_SERVER_DISCONNECTED recreates ASR up to MAX_TRANSIENT_RETRIES then fails.
        repeat(PhoneSpeechController.MAX_TRANSIENT_RETRIES + 1) { attempt ->
            val currentAsr = platform.latestAsr
            currentAsr.latestCallbacks!!.onError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
            if (attempt < PhoneSpeechController.MAX_TRANSIENT_RETRIES) {
                assertTrue(events.failures.isEmpty())
                assertEquals(1, currentAsr.destroyCount)
                platform.advanceBy(PhoneSpeechController.TRANSIENT_RETRY_MAX_MS)
            }
        }

        assertEquals(1, events.failures.size)
        assertTrue(events.failures[0].contains("Spracherkennung"))
        assertEquals(listOf(true, false), events.listeningStates)
    }

    @Test
    fun insufficientPermissionsFailsImmediatelyWithActionableGermanPrompt() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        engine.start()
        platform.completeTtsInit(tts)
        engine.listen(true)

        platform.latestAsr.latestCallbacks!!.onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        assertEquals(1, events.failures.size)
        assertTrue(events.failures[0].contains("Mikrofonzugriff"))
        assertTrue(platform.timers.isEmpty())
    }

    @Test
    fun asrStartAndResultWatchdogsRecoverFromHungRecognitionService() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        engine.start()
        platform.completeTtsInit(tts)
        engine.listen(true)

        val firstAsr = platform.latestAsr
        // Never fires onReadyForSpeech -> start watchdog triggers recreate & retry.
        platform.advanceBy(PhoneSpeechController.ASR_START_TIMEOUT_MS)
        assertEquals(1, firstAsr.destroyCount)
        platform.advanceBy(PhoneSpeechController.TRANSIENT_RETRY_BASE_MS)
        assertEquals(2, platform.createdAsrs.size)

        // Second ASR fires onReadyForSpeech + onEndOfSpeech but hangs without onResults.
        val secondAsr = platform.latestAsr
        secondAsr.latestCallbacks!!.onReadyForSpeech()
        secondAsr.latestCallbacks!!.onEndOfSpeech()
        platform.advanceBy(PhoneSpeechController.ASR_RESULT_TIMEOUT_MS)
        assertEquals(1, secondAsr.destroyCount)
        platform.advanceBy(PhoneSpeechController.TRANSIENT_RETRY_MAX_MS)
        assertEquals(3, platform.createdAsrs.size)

        // Third ASR succeeds cleanly.
        platform.latestAsr.latestCallbacks!!.onResults(listOf("Wieder da"))
        assertEquals(listOf("Wieder da"), events.inputs)
        assertTrue(events.failures.isEmpty())
    }

    @Test
    fun startupAndTtsFailuresReportLocalizedGuidanceAndCleanUp() {
        // 1. No ASR provider
        run {
            val platform = FakePlatform().apply { asrAvailable = false }
            val (engine, _, events) = newEngine(platform = platform)
            engine.start()
            assertEquals(0, events.readyCount)
            assertEquals(listOf(PhoneSpeechController.MSG_ASR_UNAVAILABLE), events.failures)
        }

        // 2. TTS init failure
        run {
            val (engine, platform, events) = newEngine()
            engine.start()
            val asr = platform.latestAsr
            platform.completeTtsInit(null)
            assertEquals(0, events.readyCount)
            assertEquals(1, asr.destroyCount)
            assertEquals(listOf(PhoneSpeechController.MSG_TTS_INIT_FAILED), events.failures)
        }

        // 3. TTS init timeout cancels pending init
        run {
            val (engine, platform, events) = newEngine()
            engine.start()
            val asr = platform.latestAsr
            platform.advanceBy(PhoneSpeechController.TTS_INIT_TIMEOUT_MS)
            assertEquals(0, events.readyCount)
            assertEquals(1, asr.destroyCount)
            assertEquals(1, platform.pendingTtsInitCancelCount)
            assertEquals(listOf(PhoneSpeechController.MSG_TTS_TIMEOUT), events.failures)
        }

        // 4. TTS missing language data
        run {
            val (engine, platform, events) = newEngine()
            val tts = FakeTtsHandle().apply { configureOutcome = TtsConfigOutcome.MISSING_DATA }
            engine.start()
            platform.completeTtsInit(tts)
            assertEquals(0, events.readyCount)
            assertEquals(1, tts.shutdownCount)
            assertEquals(listOf(PhoneSpeechController.MSG_TTS_MISSING_DATA), events.failures)
        }

        // 5. TTS runtime network error emits speaking(false) + localized prompt
        run {
            val (engine, platform, events) = newEngine()
            val tts = FakeTtsHandle()
            engine.start()
            platform.completeTtsInit(tts)
            engine.speak("Hallo")
            val u = tts.spoken[0]
            u.callbacks.onStart(u.utteranceId)
            u.callbacks.onError(u.utteranceId, TextToSpeech.ERROR_NETWORK)
            assertEquals(listOf(true, false), events.speakingStates)
            assertEquals(1, events.failures.size)
            assertTrue(events.failures[0].contains("Offline-Stimme"))
            assertEquals(1, tts.shutdownCount)
        }
    }

    @Test
    fun longTextChunksCleanlyWithoutCuttingSurrogatePairsAndPlaysSequentially() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle(maxSpeechInputLength = 250)
        engine.start()
        platform.completeTtsInit(tts)

        val longGerman = buildString {
            repeat(12) { idx ->
                append("Satz Nummer ${idx + 1} enthält eine längere Antwort für das Gespräch im Auto. ")
            }
        }
        engine.speak(longGerman)

        val delivered = mutableListOf<String>()
        while (tts.spoken.size > delivered.size) {
            val next = tts.spoken[delivered.size]
            assertTrue("Chunk exceeds maxSpeechInputLength", next.text.length <= 250)
            delivered.add(next.text)
            next.callbacks.onStart(next.utteranceId)
            next.callbacks.onDone(next.utteranceId)
        }

        assertTrue("Expected multiple chunks", delivered.size >= 3)
        assertEquals(longGerman.trim().replace(Regex("\\s+"), " "), delivered.joinToString(" ").replace(Regex("\\s+"), " "))
        assertEquals(listOf(true, false), events.speakingStates)

        // Surrogate pair preservation in hard split.
        val emojis = "😀".repeat(6) // 12 UTF-16 code units
        val emojiChunks = splitForTts(emojis, 5)
        assertTrue(emojiChunks.all { chunk -> !Character.isHighSurrogate(chunk.last()) && !Character.isLowSurrogate(chunk.first()) })
        assertEquals(emojis, emojiChunks.joinToString(""))
    }

    @Test
    fun closeCancelsPendingInitAndBlocksAllStaleCallbacks() {
        // Close while STARTING (before TTS onInit fires)
        run {
            val (engine, platform, events) = newEngine()
            engine.start()
            val asr = platform.latestAsr
            val stolenInit = platform.pendingTtsInit!!
            engine.close()
            engine.close() // Idempotent
            assertEquals(1, asr.destroyCount)
            assertEquals(1, platform.pendingTtsInitCancelCount)

            val lateTts = FakeTtsHandle()
            stolenInit(lateTts)
            assertEquals(1, lateTts.shutdownCount)
            assertEquals(0, events.readyCount)
            assertTrue(events.failures.isEmpty())
        }

        // Close while active (listening + speaking history) blocks every stale callback
        run {
            val (engine, platform, events) = newEngine()
            val tts = FakeTtsHandle()
            engine.start()
            platform.completeTtsInit(tts)
            engine.listen(true)
            val asrCb = platform.latestAsr.latestCallbacks!!
            asrCb.onReadyForSpeech()

            engine.speak("Wird gleich abgebrochen.")
            val ttsSpoken = tts.spoken[0]
            ttsSpoken.callbacks.onStart(ttsSpoken.utteranceId)

            engine.close()
            assertEquals(1, platform.latestAsr.destroyCount)
            assertEquals(1, tts.stopCount)
            assertEquals(1, tts.shutdownCount)

            val listeningBefore = events.listeningStates.toList()
            val speakingBefore = events.speakingStates.toList()

            // Fire every possible stale callback and advance clock past all watchdogs.
            asrCb.onReadyForSpeech()
            asrCb.onBeginningOfSpeech()
            asrCb.onRmsChanged(8f)
            asrCb.onResults(listOf("Stale text"))
            asrCb.onError(SpeechRecognizer.ERROR_AUDIO)
            ttsSpoken.callbacks.onStart(ttsSpoken.utteranceId)
            ttsSpoken.callbacks.onDone(ttsSpoken.utteranceId)
            ttsSpoken.callbacks.onStop(ttsSpoken.utteranceId, true)
            ttsSpoken.callbacks.onError(ttsSpoken.utteranceId, TextToSpeech.ERROR_SERVICE)
            engine.listen(true)
            engine.playout(false)
            engine.speak("Ignoriert")
            platform.advanceBy(60_000)

            assertEquals(listeningBefore, events.listeningStates)
            assertEquals(speakingBefore, events.speakingStates)
            assertTrue(events.inputs.isEmpty())
            assertTrue(events.levels.isEmpty())
            assertTrue(events.failures.isEmpty())
        }
    }

    @Test
    fun ttsVoiceRankingPrefersInstalledOfflineWithCorrectLanguageAndFunctionalFallback() {
        val deDeNotInstalled = TtsVoiceOption("de-de-missing", Locale.GERMANY, Voice.QUALITY_VERY_HIGH, Voice.LATENCY_LOW, networkRequired = false, notInstalled = true)
        val deDeOnline = TtsVoiceOption("de-de-net", Locale.GERMANY, Voice.QUALITY_VERY_HIGH, Voice.LATENCY_LOW, networkRequired = true, notInstalled = false)
        val deDeOfflineLow = TtsVoiceOption("de-de-local-low", Locale.GERMANY, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, networkRequired = false, notInstalled = false)
        val deDeOfflineHigh = TtsVoiceOption("de-de-local-high", Locale.GERMANY, Voice.QUALITY_HIGH, Voice.LATENCY_LOW, networkRequired = false, notInstalled = false)
        val deAtOffline = TtsVoiceOption("de-at-local", Locale.forLanguageTag("de-AT"), Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, networkRequired = false, notInstalled = false)
        val enUsOffline = TtsVoiceOption("en-us-local", Locale.US, Voice.QUALITY_HIGH, Voice.LATENCY_LOW, networkRequired = false, notInstalled = false)

        val voices = listOf(deDeNotInstalled, deDeOnline, deDeOfflineLow, deDeOfflineHigh, deAtOffline, enUsOffline)

        // Target de-AT: exact de-AT offline beats de-DE offline, both beat online, notInstalled excluded.
        val forAt = rankTargetTtsVoices(voices, listOf(Locale.forLanguageTag("de-AT"), Locale.GERMANY, Locale.GERMAN), null)
        assertEquals(
            listOf("de-at-local", "de-de-local-high", "de-de-local-low", "de-de-net"),
            forAt.map { it.name },
        )

        // Target de-DE: high-quality installed offline de-DE wins over normal offline and online.
        val forDe = rankTargetTtsVoices(voices, listOf(Locale.GERMANY, Locale.GERMAN), null)
        assertEquals("de-de-local-high", forDe.first().name)
        assertFalse(forDe.any { it.name == "de-de-missing" })

        // Functional fallback when target language (e.g. Japanese) is absent: picks device/installed offline.
        val forJa = rankTargetTtsVoices(voices, listOf(Locale.JAPAN, Locale.JAPANESE), null)
        assertTrue(forJa.isEmpty())
        val fallback = rankFallbackTtsVoices(voices, Locale.US, defaultVoiceName = "en-us-local")
        assertNotNull(fallback.firstOrNull())
        assertEquals("en-us-local", fallback.first().name)
        assertFalse(fallback.any { it.name == "de-de-missing" })
    }

    @Test
    fun securityExceptionOnStartListeningFailsImmediatelyWithPermissionPrompt() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        engine.start()
        platform.latestAsr.throwOnStart = SecurityException("RECORD_AUDIO denied")
        platform.completeTtsInit(tts)

        engine.listen(true)
        assertEquals(1, events.failures.size)
        assertTrue(events.failures[0].contains("Mikrofonzugriff"))
        assertTrue(platform.timers.isEmpty())
    }

    @Test
    fun playoutFalseBeforeReadyHoldsSpeechUntilPlayoutTrue() {
        val (engine, platform, events) = newEngine()
        val tts = FakeTtsHandle()
        events.onReadyAction = {
            engine.speak("Begrüßung wartet auf Maps.")
        }

        engine.start()
        engine.playout(false)
        platform.completeTtsInit(tts)

        assertEquals(1, events.readyCount)
        assertTrue(tts.spoken.isEmpty())
        assertTrue(events.speakingStates.isEmpty())

        engine.playout(true)
        assertEquals(1, tts.spoken.size)
        assertEquals("Begrüßung wartet auf Maps.", tts.spoken[0].text)
        tts.spoken[0].callbacks.onStart(tts.spoken[0].utteranceId)
        tts.spoken[0].callbacks.onDone(tts.spoken[0].utteranceId)
        assertEquals(listOf(true, false), events.speakingStates)
    }

    @Test
    fun ttsStartAndDoneWatchdogsHandleStuckTtsEngine() {
        // 1. TTS never calls onStart -> fails with localized timeout prompt.
        run {
            val (engine, platform, events) = newEngine()
            val tts = FakeTtsHandle()
            engine.start()
            platform.completeTtsInit(tts)
            engine.speak("Hängt vor dem Start.")
            platform.advanceBy(PhoneSpeechController.TTS_START_TIMEOUT_MS)

            assertEquals(1, tts.stopCount)
            assertEquals(1, tts.shutdownCount)
            assertEquals(listOf(PhoneSpeechController.MSG_TTS_TIMEOUT), events.failures)
        }

        // 2. TTS fires onStart but never fires onDone -> done watchdog recovers & resumes ASR.
        run {
            val (engine, platform, events) = newEngine()
            val tts = FakeTtsHandle()
            engine.start()
            platform.completeTtsInit(tts)
            engine.listen(true)
            platform.latestAsr.latestCallbacks!!.onReadyForSpeech()

            engine.speak("Kurz")
            val u = tts.spoken[0]
            u.callbacks.onStart(u.utteranceId)
            assertEquals(listOf(true), events.speakingStates)

            platform.advanceBy(PhoneSpeechController.TTS_DONE_WATCHDOG_MIN_MS + 1_000L)
            assertEquals(1, tts.stopCount)
            assertEquals(listOf(true, false), events.speakingStates)
            assertTrue(events.failures.isEmpty())

            platform.advanceBy(PhoneSpeechController.TTS_RESUME_DELAY_MS)
            assertEquals(2, platform.latestAsr.requests.size)
        }
    }

    @Test
    fun reentrantCloseInsideReadyInputAndFailureIsSafe() {
        // Re-entrant close inside ready()
        run {
            val (engine, platform, events) = newEngine()
            val tts = FakeTtsHandle()
            events.onReadyAction = {
                engine.listen(true)
                engine.close()
            }
            engine.start()
            platform.completeTtsInit(tts)
            assertEquals(1, events.readyCount)
            assertTrue(platform.latestAsr.requests.isEmpty())
            assertEquals(1, tts.shutdownCount)
        }

        // Re-entrant close inside input()
        run {
            val (engine, platform, events) = newEngine()
            val tts = FakeTtsHandle()
            events.onInputAction = { engine.close() }
            engine.start()
            platform.completeTtsInit(tts)
            engine.listen(true)
            platform.latestAsr.latestCallbacks!!.onResults(listOf("Sofort auflegen"))
            platform.advanceBy(5_000)
            assertEquals(1, platform.latestAsr.requests.size)
            assertEquals(1, platform.latestAsr.destroyCount)
        }

        // Re-entrant close inside failure()
        run {
            val (engine, platform, events) = newEngine()
            val tts = FakeTtsHandle()
            events.onFailureAction = { engine.close() }
            engine.start()
            platform.completeTtsInit(tts)
            engine.listen(true)
            platform.latestAsr.latestCallbacks!!.onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            assertEquals(1, events.failures.size)
            assertEquals(1, tts.shutdownCount)
        }
    }
}
