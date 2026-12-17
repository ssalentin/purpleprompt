package dev.t3talk.audio

import android.media.AudioDeviceInfo
import android.os.Build

/**
 * Maps Android [AudioDeviceInfo] instances into [RouteDevice] values safely across
 * API 26..36 (`minSdk 26`, `compileSdk 36`).
 */
internal object AudioDeviceMapper {

    fun toRouteDevice(device: AudioDeviceInfo, requireSink: Boolean = true): RouteDevice? {
        if (requireSink && !device.isSink) return null
        val category = mapCategory(device.type) ?: return null
        val productName = try {
            device.productName?.toString()
        } catch (_: Throwable) {
            null
        }
        return RouteDevice(
            id = device.id,
            category = category,
            rawProductName = productName,
        )
    }

    fun isRelevantDevice(device: AudioDeviceInfo): Boolean {
        return device.isSink && mapCategory(device.type) != null
    }

    private fun mapCategory(deviceType: Int): RouteCategory? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET
        ) {
            return RouteCategory.BLUETOOTH_BLE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            deviceType == AudioDeviceInfo.TYPE_HEARING_AID
        ) {
            return RouteCategory.HEARING_AID
        }
        return when (deviceType) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> RouteCategory.BLUETOOTH_SCO
            AudioDeviceInfo.TYPE_USB_HEADSET -> RouteCategory.USB_HEADSET
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> RouteCategory.WIRED_HEADSET
            AudioDeviceInfo.TYPE_USB_DEVICE -> RouteCategory.USB_DEVICE
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> RouteCategory.WIRED_HEADPHONES
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> RouteCategory.SPEAKER
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> RouteCategory.EARPIECE
            else -> null
        }
    }
}
