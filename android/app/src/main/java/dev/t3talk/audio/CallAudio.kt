package dev.t3talk.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executor

/**
 * Hands-free Android audio routing and audio-focus controller for Purple Prompt voice calls.
 *
 * Designed to pair with WebRTC's `JavaAudioDeviceModule` (which owns `AudioRecord`,
 * `AudioTrack`, mute state, and hardware/software AEC/NS/AGC) inside the app's call
 * foreground service.
 *
 * ### Behavior
 * - Acquires transient voice-communication audio focus (`AUDIOFOCUS_GAIN_TRANSIENT` with
 *   `USAGE_VOICE_COMMUNICATION` / `CONTENT_TYPE_SPEECH`) so background music/podcasts pause
 *   during the call and automatically resume on [stop].
 * - Sets [AudioManager.MODE_IN_COMMUNICATION] before WebRTC starts capturing/playing, and
 *   restores the previous mode on [stop] without clobbering an active cellular phone call.
 * - Routes hands-free automatically by priority:
 *   1. Bluetooth LE Audio headset (`TYPE_BLE_HEADSET`, API 31+)
 *   2. Bluetooth HFP / car hands-free (`TYPE_BLUETOOTH_SCO`)
 *   3. Bluetooth hearing aid (`TYPE_HEARING_AID`, API 28+)
 *   4. USB headset / USB audio (`TYPE_USB_HEADSET`, `TYPE_USB_DEVICE`)
 *   5. Wired headset / wired headphones / car AUX (`TYPE_WIRED_HEADSET`, `TYPE_WIRED_HEADPHONES`)
 *   6. Built-in phone output: defaults to **speakerphone** (`Lautsprecher`), toggleable
 *      with earpiece (`Hörer`) via [toggleSpeaker] when no external headset is active.
 * - Reports concise German route names via [onRoute] whenever the active route changes.
 * - Handles temporary navigation prompts (`AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` and non-telephony
 *   `AUDIOFOCUS_LOSS_TRANSIENT`) by preserving the current call route and notifying [onNavigation]
 *   with `true` on pause and `false` on `AUDIOFOCUS_GAIN`, declaring `CONTENT_TYPE_SPEECH` and
 *   `setWillPauseWhenDucked(true)` so Android delivers ducking callbacks instead of silently
 *   auto-ducking speech.
 * - Handles incoming cellular phone call modes and permanent `AUDIOFOCUS_LOSS` via [onFocusLost]
 *   without restoring stale routes afterward.
 *
 * ### Required Permissions (`AndroidManifest.xml` & Runtime)
 * - `android.permission.MODIFY_AUDIO_SETTINGS` (normal permission; required for changing
 *   audio mode, speakerphone, Bluetooth SCO, and communication device).
 * - `android.permission.BLUETOOTH_CONNECT` (runtime permission on API 31+; required to
 *   reliably route to and read names of Bluetooth headsets / car kits on Android 12+. If
 *   denied, [CallAudio] degrades safely to wired headset or speakerphone without crashing).
 * - `android.permission.BLUETOOTH` with `android:maxSdkVersion="30"` (legacy BT SCO on API 26–30).
 * - For the parent's WebRTC `AudioDeviceModule` and foreground service:
 *   `android.permission.RECORD_AUDIO` (runtime), `android.permission.FOREGROUND_SERVICE`,
 *   `android.permission.FOREGROUND_SERVICE_MICROPHONE` (API 34+), and
 *   `android.permission.POST_NOTIFICATIONS` (API 33+, runtime).
 *
 * ### Foreground Service & WebRTC Integration
 * 1. Start the `microphone` foreground service before initiating the call so background
 *    capture survives screen lock or car mount usage (Android 10+ silences background mic).
 * 2. Call [start] **before** opening WebRTC's `JavaAudioDeviceModule` capture/playback streams
 *    so `MODE_IN_COMMUNICATION` and the initial hands-free route are active first.
 * 3. Call [stop] when tearing down the WebRTC session (or inside [onFocusLost] if ending the
 *    call on interruption). [stop] is idempotent and safe to call re-entrantly from callbacks.
 *
 * ### Threading Contract
 * - [start], [toggleSpeaker], and [stop] must be called on the **main thread**.
 * - [onRoute], [onFocusLost], and [onNavigation] are always delivered on the **main thread**.
 * - No extra background threads are created; all system listeners post to the main [Looper].
 *
 * ### Caveats
 * - Car Bluetooth HFP (SCO) negotiates asynchronously (typically 200–1500 ms). If a car head
 *   unit rejects or stalls SCO for more than 4 seconds, [CallAudio] automatically falls back to
 *   wired audio or speakerphone and updates [onRoute].
 * - Classic Bluetooth HFP operates at 8 kHz (CVSD) or 16 kHz (mSBC); BLE Audio / wired / speaker
 *   preserve wider bandwidth. Android's audio pipeline resamples transparently for WebRTC.
 * - No speech audio, PCM samples, or Bluetooth MAC addresses are logged.
 */
class CallAudio(
    context: Context,
    onRoute: (String) -> Unit,
    onFocusLost: () -> Unit,
    onNavigation: (Boolean) -> Unit = {},
) {
    private val controller = CallAudioController(
        platform = AndroidCallAudioPlatform(context),
        onRoute = onRoute,
        onFocusLost = onFocusLost,
        onNavigation = onNavigation,
    )

    /**
     * Starts hands-free audio focus and routing for a voice call.
     *
     * Idempotent: calling [start] while already started is a no-op. Must be called on the
     * main thread. If audio focus is denied (for example, an active cellular phone call is
     * already in progress), leaves the system audio mode untouched and invokes `onFocusLost`.
     */
    fun start() {
        controller.start()
    }

    /**
     * Toggles between built-in speakerphone (`Lautsprecher`) and earpiece (`Hörer`) when
     * audio is routed through the phone itself.
     *
     * No-op when stopped, suspended due to focus loss, on devices without an earpiece
     * (e.g., tablets), or while an external Bluetooth or wired headset is active.
     * Must be called on the main thread.
     */
    fun toggleSpeaker() {
        controller.toggleSpeaker()
    }

    /**
     * Stops audio routing, unregisters all system listeners, restores the pre-call audio mode
     * (unless a cellular phone call is active), and abandons audio focus so paused media resumes.
     *
     * Idempotent and safe to call before [start], multiple times, or re-entrantly from
     * `onFocusLost` / `onRoute`. Must be called on the main thread.
     */
    fun stop() {
        controller.stop()
    }
}

private class AndroidCallAudioPlatform(
    context: Context,
) : CallAudioPlatform {

    private val appContext: Context = context.applicationContext ?: context
    private val audioManager: AudioManager? =
        appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            command.run()
        } else {
            mainHandler.post(command)
        }
    }

    private var focusRequest: AudioFocusRequest? = null
    private var focusRequestToken: Long = 0L
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private val api31Bridge: Api31AudioBridge? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && audioManager != null) {
            Api31AudioBridge(appContext, audioManager, mainExecutor)
        } else {
            null
        }
    private var legacyScoReceiver: BroadcastReceiver? = null
    private val cachedApi31DevicesById = HashMap<Int, AudioDeviceInfo>()

    override val sdkInt: Int
        get() = Build.VERSION.SDK_INT

    override val deviceModel: String?
        get() = Build.MODEL

    override val usesModernCommunicationApi: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    override fun isAvailable(): Boolean = audioManager != null

    override fun getAudioMode(): Int {
        val am = audioManager ?: return AudioManager.MODE_NORMAL
        return try {
            am.mode
        } catch (_: Throwable) {
            AudioManager.MODE_NORMAL
        }
    }

    override fun setAudioMode(mode: Int) {
        val am = audioManager ?: return
        try {
            am.mode = mode
        } catch (t: Throwable) {
            Log.w(TAG, "Setting audio mode failed: ${t.javaClass.simpleName}")
        }
    }

    override fun requestTransientVoiceFocus(onFocusChange: (AudioFocusEvent) -> Unit): Boolean {
        val am = audioManager ?: return false
        if (focusRequest != null) {
            abandonAudioFocus()
        }

        val token = ++focusRequestToken
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            if (token != focusRequestToken) return@OnAudioFocusChangeListener
            val event = mapAudioFocusChange(change) ?: return@OnAudioFocusChangeListener
            onFocusChange(event)
        }

        val request = buildVoiceFocusRequest(listener, mainHandler)

        val result = try {
            am.requestAudioFocus(request)
        } catch (t: Throwable) {
            Log.w(TAG, "requestAudioFocus failed: ${t.javaClass.simpleName}")
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }

        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusRequest = request
            return true
        }
        focusRequestToken++
        return false
    }

    override fun abandonAudioFocus() {
        focusRequestToken++
        val am = audioManager ?: run {
            focusRequest = null
            return
        }
        val req = focusRequest ?: return
        focusRequest = null
        try {
            am.abandonAudioFocusRequest(req)
        } catch (t: Throwable) {
            Log.w(TAG, "abandonAudioFocusRequest failed: ${t.javaClass.simpleName}")
        }
    }

    override fun registerPlatformListeners(
        onDevicesAdded: (List<RouteDevice>) -> Unit,
        onDevicesRemoved: (List<RouteDevice>) -> Unit,
        onCommunicationDeviceChanged: (RouteDevice?) -> Unit,
        onModeChanged: (Int) -> Unit,
        onLegacyScoChanged: (LegacyScoEvent, Boolean) -> Unit,
    ) {
        val am = audioManager ?: return

        val deviceCb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
                val relevant = addedDevices.mapNotNull { info ->
                    AudioDeviceMapper.toRouteDevice(info, requireSink = true)
                }
                if (relevant.isNotEmpty()) {
                    onDevicesAdded(relevant)
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
                val relevant = removedDevices.mapNotNull { info ->
                    AudioDeviceMapper.toRouteDevice(info, requireSink = true)
                }
                if (relevant.isNotEmpty()) {
                    onDevicesRemoved(relevant)
                }
            }
        }
        audioDeviceCallback = deviceCb
        try {
            am.registerAudioDeviceCallback(deviceCb, mainHandler)
        } catch (t: Throwable) {
            audioDeviceCallback = null
            Log.w(TAG, "registerAudioDeviceCallback failed: ${t.javaClass.simpleName}")
        }

        val bridge = api31Bridge
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && bridge != null) {
            bridge.registerListeners(
                onCommunicationDeviceChanged = { info ->
                    val mapped = info?.let { AudioDeviceMapper.toRouteDevice(it, requireSink = false) }
                    onCommunicationDeviceChanged(mapped)
                },
                onModeChanged = onModeChanged,
            )
        } else {
            registerLegacyScoReceiver(onLegacyScoChanged)
        }
    }

    override fun unregisterPlatformListeners() {
        val am = audioManager
        audioDeviceCallback?.let { cb ->
            audioDeviceCallback = null
            if (am != null) {
                try {
                    am.unregisterAudioDeviceCallback(cb)
                } catch (_: Throwable) {
                }
            }
        }

        api31Bridge?.unregisterListeners()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            unregisterLegacyScoReceiver()
        }
        cachedApi31DevicesById.clear()
    }

    @Suppress("DEPRECATION", "UnspecifiedRegisterReceiverFlag")
    private fun registerLegacyScoReceiver(
        onLegacyScoChanged: (LegacyScoEvent, Boolean) -> Unit,
    ) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                val state = intent.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_ERROR,
                )
                val event = when (state) {
                    AudioManager.SCO_AUDIO_STATE_CONNECTED -> LegacyScoEvent.CONNECTED
                    AudioManager.SCO_AUDIO_STATE_CONNECTING -> LegacyScoEvent.CONNECTING
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> LegacyScoEvent.DISCONNECTED
                    else -> LegacyScoEvent.ERROR
                }
                onLegacyScoChanged(event, isInitialStickyBroadcast)
            }
        }
        legacyScoReceiver = receiver
        try {
            val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            appContext.registerReceiver(receiver, filter, null, mainHandler)
        } catch (t: Throwable) {
            legacyScoReceiver = null
            Log.w(TAG, "registerReceiver(SCO) failed: ${t.javaClass.simpleName}")
        }
    }

    private fun unregisterLegacyScoReceiver() {
        legacyScoReceiver?.let { receiver ->
            legacyScoReceiver = null
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: Throwable) {
            }
        }
    }

    override fun getAvailableCommunicationDevices(): List<RouteDevice> {
        val bridge = api31Bridge ?: return emptyList()
        val raw = bridge.getAvailableCommunicationDevices()
        cachedApi31DevicesById.clear()
        val result = ArrayList<RouteDevice>(raw.size)
        for (info in raw) {
            val mapped = AudioDeviceMapper.toRouteDevice(info, requireSink = false) ?: continue
            cachedApi31DevicesById[mapped.id] = info
            result.add(mapped)
        }
        return result
    }

    override fun getActiveCommunicationDevice(): RouteDevice? {
        val bridge = api31Bridge ?: return null
        val info = bridge.getCommunicationDevice() ?: return null
        return AudioDeviceMapper.toRouteDevice(info, requireSink = false)
    }

    override fun setCommunicationDevice(deviceId: Int): Boolean {
        val bridge = api31Bridge ?: return false
        val info = cachedApi31DevicesById[deviceId] ?: return false
        return bridge.setCommunicationDevice(info)
    }

    override fun clearCommunicationDevice() {
        api31Bridge?.clearCommunicationDevice()
    }

    @Suppress("DEPRECATION")
    override fun getLegacyOutputDevices(): List<RouteDevice> {
        val am = audioManager ?: return emptyList()
        val scoAllowed = try {
            am.isBluetoothScoAvailableOffCall
        } catch (_: Throwable) {
            false
        }
        val outputs = try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Throwable) {
            emptyArray()
        }
        val result = ArrayList<RouteDevice>(outputs.size)
        for (info in outputs) {
            val mapped = AudioDeviceMapper.toRouteDevice(info, requireSink = true) ?: continue
            if (mapped.category == RouteCategory.BLUETOOTH_SCO && !scoAllowed) continue
            result.add(mapped)
        }
        return result
    }

    @Suppress("DEPRECATION")
    override fun isLegacySpeakerphoneOn(): Boolean {
        val am = audioManager ?: return false
        return try {
            am.isSpeakerphoneOn
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    override fun setLegacySpeakerphoneOn(on: Boolean) {
        val am = audioManager ?: return
        try {
            am.isSpeakerphoneOn = on
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    override fun startLegacyBluetoothSco(): Boolean {
        val am = audioManager ?: return false
        return try {
            am.isBluetoothScoOn = true
            am.startBluetoothSco()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "startBluetoothSco failed: ${t.javaClass.simpleName}")
            false
        }
    }

    @Suppress("DEPRECATION")
    override fun stopLegacyBluetoothSco() {
        val am = audioManager ?: return
        try {
            am.isBluetoothScoOn = false
            am.stopBluetoothSco()
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    override fun isLegacyBluetoothScoOn(): Boolean {
        val am = audioManager ?: return false
        return try {
            am.isBluetoothScoOn
        } catch (_: Throwable) {
            false
        }
    }

    override fun postDelayed(delayMs: Long, task: Runnable) {
        mainHandler.postDelayed(task, delayMs)
    }

    override fun cancelCallback(task: Runnable) {
        mainHandler.removeCallbacks(task)
    }

    private companion object {
        const val TAG = "PurplePromptCallAudio"
    }
}

internal fun buildVoiceFocusRequest(
    listener: AudioManager.OnAudioFocusChangeListener,
    handler: Handler,
): AudioFocusRequest {
    val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    return AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setAcceptsDelayedFocusGain(false)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener(listener, handler)
        .build()
}

internal fun mapAudioFocusChange(change: Int): AudioFocusEvent? = when (change) {
    AudioManager.AUDIOFOCUS_LOSS -> AudioFocusEvent.LOSS
    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> AudioFocusEvent.LOSS_TRANSIENT
    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK
    AudioManager.AUDIOFOCUS_GAIN,
    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE -> AudioFocusEvent.GAIN
    else -> null
}
