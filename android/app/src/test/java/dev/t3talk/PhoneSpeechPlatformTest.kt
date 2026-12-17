package dev.t3talk

import android.app.Application
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowTextToSpeech
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "de-rDE")
@LooperMode(LooperMode.Mode.PAUSED)
class PhoneSpeechPlatformTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val mainLooper get() = shadowOf(Looper.getMainLooper())

    private class RecordingEvents : PhoneEvents {
        var readyCount = 0
        val inputs = mutableListOf<String>()
        val listeningStates = mutableListOf<Boolean>()
        val speakingStates = mutableListOf<Boolean>()
        val levels = mutableListOf<Float>()
        val failures = mutableListOf<String>()
        val callbackThreads = mutableListOf<Thread>()
        var onReadyAction: (() -> Unit)? = null

        override fun ready() {
            callbackThreads.add(Thread.currentThread())
            readyCount++
            onReadyAction?.invoke()
        }

        override fun input(text: String) {
            callbackThreads.add(Thread.currentThread())
            inputs.add(text)
        }

        override fun listening(active: Boolean) {
            callbackThreads.add(Thread.currentThread())
            listeningStates.add(active)
        }

        override fun speaking(active: Boolean) {
            callbackThreads.add(Thread.currentThread())
            speakingStates.add(active)
        }

        override fun level(value: Float) {
            callbackThreads.add(Thread.currentThread())
            levels.add(value)
        }

        override fun failure(message: String) {
            callbackThreads.add(Thread.currentThread())
            failures.add(message)
        }
    }

    @After
    fun tearDown() {
        ShadowSpeechRecognizer.reset()
        ShadowTextToSpeech.reset()
    }

    private fun registerExternalRecognitionProvider(
        pkg: String = "com.google.android.tts",
        cls: String = "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService",
    ) {
        val resolveInfo = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = pkg
                name = cls
            }
        }
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent(RecognitionService.SERVICE_INTERFACE),
            resolveInfo,
        )
    }

    private fun addOfflineGermanVoice(name: String = "de-de-offline"): Voice {
        val voice = Voice(
            name,
            Locale.GERMANY,
            Voice.QUALITY_HIGH,
            Voice.LATENCY_LOW,
            false,
            emptySet(),
        )
        ShadowTextToSpeech.addVoice(voice)
        return voice
    }

    @Test
    fun hasDefaultRecognitionProviderIgnoresOwnLegacyRecognitionOnly() {
        // Manifest only declares dev.t3talk.LegacyRecognition -> no real provider installed.
        assertFalse(hasDefaultRecognitionProvider(app))

        // Registering an emulator fake provider inside the app package with another name works.
        registerExternalRecognitionProvider(pkg = app.packageName, cls = "dev.t3talk.FakeRecognitionService")
        assertTrue(hasDefaultRecognitionProvider(app))
    }

    @Test
    fun buildRecognitionIntentSetsGermanFreeFormOfflineAndApiGatedExtras() {
        val offline = buildRecognitionIntent(
            packageName = "dev.t3talk",
            request = AsrRequest(languageTag = "de-DE", preferOffline = true),
            sdkInt = Build.VERSION_CODES.TIRAMISU,
        )
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, offline.action)
        assertEquals(RecognizerIntent.LANGUAGE_MODEL_FREE_FORM, offline.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL))
        assertEquals("dev.t3talk", offline.getStringExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE))
        assertEquals("de-DE", offline.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertEquals("de-DE", offline.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE))
        assertTrue(offline.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))
        assertFalse(offline.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
        assertEquals(
            RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY,
            offline.getStringExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING),
        )

        val onlineApi26 = buildRecognitionIntent(
            packageName = "dev.t3talk",
            request = AsrRequest(languageTag = "de-AT", preferOffline = false),
            sdkInt = Build.VERSION_CODES.O,
        )
        assertEquals("de-AT", onlineApi26.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertFalse(onlineApi26.hasExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE))
        assertFalse(onlineApi26.hasExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING))
    }

    @Test
    fun phoneSpeechFailsCleanlyWhenNoRecognitionProviderExists() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
        val events = RecordingEvents()
        val engine: PhoneEngine = PhoneSpeech(app, Speech(), events)

        engine.start()
        mainLooper.idle()

        assertEquals(0, events.readyCount)
        assertEquals(listOf(PhoneSpeechController.MSG_ASR_UNAVAILABLE), events.failures)
        engine.close()
    }

    @Test
    fun phoneSpeechEndToEndGermanConversationWithDefaultProviderAndOfflineVoicePreference() {
        registerExternalRecognitionProvider()
        val onlineDe = Voice(
            "de-de-online",
            Locale.GERMANY,
            Voice.QUALITY_VERY_HIGH,
            Voice.LATENCY_LOW,
            true,
            emptySet(),
        )
        val notInstalledDe = Voice(
            "de-de-missing",
            Locale.GERMANY,
            Voice.QUALITY_VERY_HIGH,
            Voice.LATENCY_VERY_LOW,
            false,
            setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED),
        )
        val offlineDe = addOfflineGermanVoice("de-de-local")
        ShadowTextToSpeech.addVoice(onlineDe)
        ShadowTextToSpeech.addVoice(notInstalledDe)

        val events = RecordingEvents()
        val engine: PhoneEngine = PhoneSpeech(
            context = app,
            speech = Speech(language = "de", pace = "fast", pitch = "high"),
            events = events,
        )

        events.onReadyAction = {
            engine.listen(true)
        }

        engine.start()
        val ttsInstance = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotNull(ttsInstance)
        val shadowTts = shadowOf(ttsInstance)
        shadowTts.onInitListener.onInit(TextToSpeech.SUCCESS)
        mainLooper.idle()

        // Ready emitted once; installed offline German voice chosen over online/notInstalled.
        assertEquals(1, events.readyCount)
        assertEquals(offlineDe, shadowTts.currentVoice)

        val sr = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertNotNull(sr)
        val shadowSr = shadowOf(sr)
        val intent = shadowSr.lastRecognizerIntent
        assertNotNull(intent)
        assertEquals("de-DE", intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertTrue(intent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))

        // Simulate user speaking.
        shadowSr.triggerOnReadyForSpeech(Bundle())
        shadowSr.triggerOnRmsChanged(4f)
        shadowSr.triggerOnResults(
            Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("Wie ist der Status?"))
            },
        )
        mainLooper.idle()

        assertEquals(listOf(true), events.listeningStates)
        assertEquals(listOf("Wie ist der Status?"), events.inputs)
        assertEquals(1, events.levels.size)
        assertEquals(0.5f, events.levels[0], 0.0001f)

        // Speak reply -> pauses ASR, plays via Android TTS, then auto-resumes ASR after echo guard.
        engine.speak("Alle Tests sind grün.")
        assertEquals(listOf(true, false), events.listeningStates)
        assertEquals("Alle Tests sind grün.", shadowTts.lastSpokenText)

        // Robolectric ShadowTextToSpeech posts onStart + onDone on main looper.
        mainLooper.idle()
        assertEquals(listOf(true, false), events.speakingStates)

        // Advance past echo guard -> continuous recognition automatically resumes.
        mainLooper.idleFor(Duration.ofMillis(PhoneSpeechController.TTS_RESUME_DELAY_MS))
        shadowSr.triggerOnReadyForSpeech(Bundle())
        mainLooper.idle()
        assertEquals(listOf(true, false, true), events.listeningStates)

        // Graceful close destroys SpeechRecognizer and shuts down TextToSpeech.
        engine.close()
        mainLooper.idle()
        assertTrue(shadowSr.isDestroyed)
        assertTrue(shadowTts.isShutdown)

        // Every PhoneEvents callback was delivered on the main thread.
        val mainThread = Looper.getMainLooper().thread
        assertTrue(events.callbackThreads.isNotEmpty())
        assertTrue(events.callbackThreads.all { it === mainThread })
    }

    @Test
    fun ttsFunctionalFallbackUsesAvailableLanguageWhenGermanMissing() {
        registerExternalRecognitionProvider()
        val enOffline = Voice(
            "en-us-local",
            Locale.US,
            Voice.QUALITY_HIGH,
            Voice.LATENCY_LOW,
            false,
            emptySet(),
        )
        ShadowTextToSpeech.addVoice(enOffline)

        val events = RecordingEvents()
        val engine = PhoneSpeech(app, Speech(language = "de"), events)
        engine.start()
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
        mainLooper.idle()

        assertEquals(1, events.readyCount)
        assertTrue(events.failures.isEmpty())
        assertEquals(enOffline, shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).currentVoice)
        engine.close()
    }

    @Test
    fun api33SupportProbeRefinesOnlineFallbackWhenGermanNotInstalledOffline() {
        registerExternalRecognitionProvider()
        addOfflineGermanVoice()
        val events = RecordingEvents()
        val engine = PhoneSpeech(app, Speech(language = "de"), events)

        engine.start()
        val sr = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        val shadowSr = shadowOf(sr)
        val support = RecognitionSupport.Builder()
            .addInstalledOnDeviceLanguage("en-US")
            .addOnlineLanguage("de-DE")
            .build()
        shadowSr.triggerSupportResult(support)

        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
        mainLooper.idle()

        engine.listen(true)
        val intent = shadowSr.lastRecognizerIntent
        assertEquals("de-DE", intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertFalse(
            "Expected online fallback when de-DE is absent from installedOnDeviceLanguages",
            intent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false),
        )
        engine.close()
    }

    @Test
    fun ttsCallbacksFromBinderThreadAreMarshalledToMainThread() {
        registerExternalRecognitionProvider()
        addOfflineGermanVoice()
        val events = RecordingEvents()
        val engine = PhoneSpeech(app, Speech(), events)
        engine.start()

        val ttsInstance = ShadowTextToSpeech.getLastTextToSpeechInstance()
        val shadowTts = shadowOf(ttsInstance)
        val mainThread = Looper.getMainLooper().thread

        // Deliver onInit from a simulated background thread.
        val initLatch = CountDownLatch(1)
        val initErr = AtomicReference<Throwable?>()
        Thread {
            try {
                shadowTts.onInitListener.onInit(TextToSpeech.SUCCESS)
            } catch (t: Throwable) {
                initErr.set(t)
            } finally {
                initLatch.countDown()
            }
        }.start()
        assertTrue(initLatch.await(3, TimeUnit.SECONDS))
        assertNull(initErr.get())

        mainLooper.idle()
        assertEquals(1, events.readyCount)
        assertTrue(events.callbackThreads.all { it === mainThread })

        // Deliver UtteranceProgressListener callbacks from a simulated Binder thread.
        val listener = shadowTts.utteranceProgressListener
        assertNotNull(listener)
        engine.speak("Hintergrund-Test")

        val binderLatch = CountDownLatch(1)
        val binderErr = AtomicReference<Throwable?>()
        Thread {
            try {
                // Use the exact utterance id generated for session 1, utterance 1.
                listener.onStart("t3talk-1-1")
                listener.onDone("t3talk-1-1")
            } catch (t: Throwable) {
                binderErr.set(t)
            } finally {
                binderLatch.countDown()
            }
        }.start()
        assertTrue(binderLatch.await(3, TimeUnit.SECONDS))
        assertNull(binderErr.get())

        mainLooper.idle()
        assertEquals(listOf(true, false), events.speakingStates)
        assertTrue(events.callbackThreads.all { it === mainThread })
        engine.close()
    }

    @Test
    @Config(sdk = [26], qualifiers = "de-rDE")
    fun worksOnMinSdk26WithoutApi31Or33Apis() {
        registerExternalRecognitionProvider()
        addOfflineGermanVoice()
        val events = RecordingEvents()
        val engine = PhoneSpeech(app, Speech(language = "de"), events)

        engine.start()
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
        mainLooper.idle()
        assertEquals(1, events.readyCount)

        engine.listen(true)
        val intent = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()).lastRecognizerIntent
        assertEquals("de-DE", intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertTrue(intent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))
        assertFalse(intent.hasExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING))
        engine.close()
    }
}
