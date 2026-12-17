package dev.t3talk.audio

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class CallAudioFocusRequestTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun voiceFocusRequestUsesSpeechAttributesAndWillPauseWhenDucked() {
        val listener = AudioManager.OnAudioFocusChangeListener { }
        val request = buildVoiceFocusRequest(listener, Handler(Looper.getMainLooper()))

        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, request.focusGain)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, request.audioAttributes.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, request.audioAttributes.contentType)
        assertTrue(request.willPauseWhenDucked())
        assertFalse(request.acceptsDelayedFocusGain())
    }

    @Test
    fun mapAudioFocusChangeCoversLossAndGainVariants() {
        assertEquals(AudioFocusEvent.LOSS, mapAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS))
        assertEquals(
            AudioFocusEvent.LOSS_TRANSIENT,
            mapAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT),
        )
        assertEquals(
            AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK,
            mapAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK),
        )
        assertEquals(AudioFocusEvent.GAIN, mapAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN))
        assertEquals(
            AudioFocusEvent.GAIN,
            mapAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT),
        )
        assertEquals(
            AudioFocusEvent.GAIN,
            mapAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK),
        )
        assertEquals(
            AudioFocusEvent.GAIN,
            mapAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE),
        )
        assertNull(mapAudioFocusChange(AudioManager.AUDIOFOCUS_NONE))
    }

    @Test
    fun callAudioSupportsOptionalOnNavigationAndReceivesDuckingCallbacksWithoutStaleDelivery() {
        val audioManager = app.getSystemService(AudioManager::class.java)!!
        val shadowAudio = shadowOf(audioManager)

        // Default 3-argument constructor remains source-compatible.
        val defaultCallAudio = CallAudio(app, onRoute = {}, onFocusLost = {})
        defaultCallAudio.start()
        defaultCallAudio.stop()

        val navigationEvents = mutableListOf<Boolean>()
        var focusLostCount = 0
        val callAudio = CallAudio(
            context = app,
            onRoute = {},
            onFocusLost = { focusLostCount++ },
            onNavigation = { navigationEvents.add(it) },
        )

        callAudio.start()

        val focusRecord = shadowAudio.lastAudioFocusRequest
        assertNotNull(focusRecord)
        val androidRequest = focusRecord.audioFocusRequest
        assertNotNull(androidRequest)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, androidRequest.audioAttributes.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, androidRequest.audioAttributes.contentType)
        assertTrue(androidRequest.willPauseWhenDucked())
        assertFalse(androidRequest.acceptsDelayedFocusGain())

        val listener = focusRecord.listener
        assertNotNull(listener)

        // Temporary ducking and transient losses notify pause=true once, restore=false once on gain.
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true), navigationEvents)
        assertEquals(0, focusLostCount)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true, false), navigationEvents)
        assertEquals(0, focusLostCount)

        // After stop(), stale callbacks on the abandoned listener are ignored.
        callAudio.stop()
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true, false), navigationEvents)
        assertEquals(0, focusLostCount)

        // Permanent LOSS triggers onFocusLost() and does not emit onNavigation(false) on later GAIN.
        callAudio.start()
        val secondListener = shadowAudio.lastAudioFocusRequest.listener
        secondListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        secondListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        secondListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true, false, true), navigationEvents)
        assertEquals(1, focusLostCount)

        callAudio.stop()
    }
}
