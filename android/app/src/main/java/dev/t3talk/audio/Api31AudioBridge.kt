package dev.t3talk.audio

import android.Manifest
import android.annotation.TargetApi
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import java.util.concurrent.Executor

/**
 * Isolates Android 12+ (API 31+) communication-device and mode-change APIs so
 * [CallAudio] never loads API 31 classes during verification on API 26–30 devices
 * and stays clean under `NewApi` lint checks with `minSdk 26`.
 */
@TargetApi(Build.VERSION_CODES.S)
internal class Api31AudioBridge(
    private val appContext: Context,
    private val audioManager: AudioManager,
    private val executor: Executor,
) {
    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var modeChangedListener: AudioManager.OnModeChangedListener? = null

    fun registerListeners(
        onCommunicationDeviceChanged: (AudioDeviceInfo?) -> Unit,
        onModeChanged: (Int) -> Unit,
    ) {
        val commListener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            onCommunicationDeviceChanged(device)
        }
        commDeviceListener = commListener
        try {
            audioManager.addOnCommunicationDeviceChangedListener(executor, commListener)
        } catch (t: Throwable) {
            commDeviceListener = null
            Log.w(TAG, "addOnCommunicationDeviceChangedListener failed: ${t.javaClass.simpleName}")
        }

        val modeListener = AudioManager.OnModeChangedListener { mode ->
            onModeChanged(mode)
        }
        modeChangedListener = modeListener
        try {
            audioManager.addOnModeChangedListener(executor, modeListener)
        } catch (t: Throwable) {
            modeChangedListener = null
            Log.w(TAG, "addOnModeChangedListener failed: ${t.javaClass.simpleName}")
        }
    }

    fun unregisterListeners() {
        commDeviceListener?.let { listener ->
            commDeviceListener = null
            try {
                audioManager.removeOnCommunicationDeviceChangedListener(listener)
            } catch (_: Throwable) {
            }
        }
        modeChangedListener?.let { listener ->
            modeChangedListener = null
            try {
                audioManager.removeOnModeChangedListener(listener)
            } catch (_: Throwable) {
            }
        }
    }

    fun getAvailableCommunicationDevices(): List<AudioDeviceInfo> {
        return try {
            audioManager.availableCommunicationDevices
        } catch (se: SecurityException) {
            Log.w(TAG, "availableCommunicationDevices denied: ${se.javaClass.simpleName}")
            emptyList()
        } catch (t: Throwable) {
            Log.w(TAG, "availableCommunicationDevices failed: ${t.javaClass.simpleName}")
            emptyList()
        }
    }

    fun getCommunicationDevice(): AudioDeviceInfo? {
        return try {
            audioManager.communicationDevice
        } catch (_: Throwable) {
            null
        }
    }

    fun setCommunicationDevice(device: AudioDeviceInfo): Boolean {
        val mapped = AudioDeviceMapper.toRouteDevice(device, requireSink = false)
        if (mapped != null && mapped.category.isBluetooth && !hasBluetoothConnectPermission()) {
            // Some Android 12+ builds allow routing to an already-listed BT device with only
            // MODIFY_AUDIO_SETTINGS, while stricter builds throw SecurityException. Catch cleanly
            // so the caller can immediately fall back to wired audio or speakerphone.
            return try {
                audioManager.setCommunicationDevice(device)
            } catch (_: SecurityException) {
                false
            } catch (_: Throwable) {
                false
            }
        }
        return try {
            audioManager.setCommunicationDevice(device)
        } catch (se: SecurityException) {
            Log.w(TAG, "setCommunicationDevice denied: ${se.javaClass.simpleName}")
            false
        } catch (t: Throwable) {
            Log.w(TAG, "setCommunicationDevice failed: ${t.javaClass.simpleName}")
            false
        }
    }

    fun clearCommunicationDevice() {
        try {
            audioManager.clearCommunicationDevice()
        } catch (_: Throwable) {
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    private companion object {
        const val TAG = "PurplePromptCallAudio"
    }
}
