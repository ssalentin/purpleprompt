package dev.t3talk.audio

/**
 * Pure, Android-free routing policy and German label formatting for [CallAudio].
 *
 * Kept independent of Android framework classes so every routing priority,
 * fallback, toggle, telephony-mode guard, and label-sanitization rule can be
 * exhaustively unit-tested on the JVM.
 */
internal enum class RouteCategory(
    /** Lower value = higher automatic routing priority. */
    val priority: Int,
    /** True for headsets, car kits, hearing aids, and wired/USB accessories. */
    val isExternal: Boolean,
    /** True for Bluetooth routes whose link activates asynchronously (BLE/SCO). */
    val isBluetooth: Boolean,
) {
    BLUETOOTH_BLE(priority = 1, isExternal = true, isBluetooth = true),
    BLUETOOTH_SCO(priority = 2, isExternal = true, isBluetooth = true),
    HEARING_AID(priority = 3, isExternal = true, isBluetooth = true),
    USB_HEADSET(priority = 4, isExternal = true, isBluetooth = false),
    WIRED_HEADSET(priority = 5, isExternal = true, isBluetooth = false),
    USB_DEVICE(priority = 6, isExternal = true, isBluetooth = false),
    WIRED_HEADPHONES(priority = 7, isExternal = true, isBluetooth = false),
    SPEAKER(priority = 8, isExternal = false, isBluetooth = false),
    EARPIECE(priority = 9, isExternal = false, isBluetooth = false),
}

internal enum class PhoneOutput {
    SPEAKER,
    EARPIECE,
}

internal data class RouteDevice(
    val id: Int,
    val category: RouteCategory,
    val rawProductName: String? = null,
)

internal data class RouteDecision(
    /** Selected output device, or null if no known devices were enumerated. */
    val target: RouteDevice?,
    /** User-facing German route name for UI display. */
    val label: String,
    /** True when audio is routed through built-in phone speaker or earpiece. */
    val isUsingPhone: Boolean,
)

internal object AudioRoutePolicy {
    // Numeric AudioManager.MODE_* values mirrored here so this object stays pure JVM.
    private const val MODE_RINGTONE = 1
    private const val MODE_IN_CALL = 2
    private const val MODE_CALL_SCREENING = 4 // API 30+
    private const val MODE_CALL_REDIRECT = 5 // API 33+

    private const val MAX_BLUETOOTH_NAME_LENGTH = 24

    const val LABEL_SPEAKER = "Lautsprecher"
    const val LABEL_EARPIECE = "Hörer"
    const val LABEL_BLUETOOTH = "Bluetooth"
    const val LABEL_HEARING_AID = "Hörgerät"
    const val LABEL_USB_HEADSET = "USB-Headset"
    const val LABEL_WIRED_HEADSET = "Headset"
    const val LABEL_WIRED_HEADPHONES = "Kopfhörer"

    /**
     * Selects the best communication audio route from [devices].
     *
     * Priority:
     * 1. Highest-priority non-failed external device (BLE Audio > BT SCO / Car HFP >
     *    Hearing Aid > USB Headset > Wired Headset > USB Audio > Wired Headphones / AUX).
     * 2. Built-in phone output matching [phoneOutput] (default [PhoneOutput.SPEAKER]),
     *    falling back to the other built-in output if the requested one is unavailable
     *    (for example, tablets without an earpiece).
     */
    fun selectRoute(
        devices: List<RouteDevice>,
        phoneOutput: PhoneOutput,
        failedDeviceIds: Set<Int> = emptySet(),
        deviceModel: String? = null,
    ): RouteDecision {
        val eligible = devices.filterNot { it.id in failedDeviceIds }

        val bestExternal = eligible
            .filter { it.category.isExternal }
            .minByOrNull { it.category.priority }

        if (bestExternal != null) {
            return RouteDecision(
                target = bestExternal,
                label = formatRouteLabel(bestExternal, phoneOutput, deviceModel),
                isUsingPhone = false,
            )
        }

        val preferredCategory = when (phoneOutput) {
            PhoneOutput.SPEAKER -> RouteCategory.SPEAKER
            PhoneOutput.EARPIECE -> RouteCategory.EARPIECE
        }
        val fallbackCategory = when (phoneOutput) {
            PhoneOutput.SPEAKER -> RouteCategory.EARPIECE
            PhoneOutput.EARPIECE -> RouteCategory.SPEAKER
        }

        val builtIn = eligible.firstOrNull { it.category == preferredCategory }
            ?: eligible.firstOrNull { it.category == fallbackCategory }
            // Even if a built-in device was somehow marked failed, still prefer any speaker/earpiece
            ?: devices.firstOrNull { it.category == preferredCategory }
            ?: devices.firstOrNull { it.category == fallbackCategory }

        return RouteDecision(
            target = builtIn,
            label = formatRouteLabel(builtIn, phoneOutput, deviceModel),
            isUsingPhone = true,
        )
    }

    /**
     * Computes the new [PhoneOutput] when the user invokes speaker toggle.
     *
     * Only toggles between [PhoneOutput.SPEAKER] and [PhoneOutput.EARPIECE] when
     * no external headset/Bluetooth device is active and an earpiece is actually
     * available (or when no built-in device list is available on legacy fallback).
     */
    fun togglePhoneOutput(
        current: PhoneOutput,
        devices: List<RouteDevice>,
        failedDeviceIds: Set<Int> = emptySet(),
    ): PhoneOutput {
        val eligible = devices.filterNot { it.id in failedDeviceIds }
        val hasActiveExternal = eligible.any { it.category.isExternal }
        if (hasActiveExternal) {
            return current
        }

        return when (current) {
            PhoneOutput.SPEAKER -> {
                val hasBuiltInInfo = devices.any { !it.category.isExternal }
                val hasEarpiece = devices.any { it.category == RouteCategory.EARPIECE }
                if (!hasBuiltInInfo || hasEarpiece) PhoneOutput.EARPIECE else PhoneOutput.SPEAKER
            }
            PhoneOutput.EARPIECE -> PhoneOutput.SPEAKER
        }
    }

    /**
     * Formats a concise, user-facing German route label.
     */
    fun formatRouteLabel(
        device: RouteDevice?,
        fallbackPhoneOutput: PhoneOutput = PhoneOutput.SPEAKER,
        deviceModel: String? = null,
    ): String {
        if (device == null) {
            return when (fallbackPhoneOutput) {
                PhoneOutput.SPEAKER -> LABEL_SPEAKER
                PhoneOutput.EARPIECE -> LABEL_EARPIECE
            }
        }
        return when (device.category) {
            RouteCategory.BLUETOOTH_BLE,
            RouteCategory.BLUETOOTH_SCO -> {
                val name = sanitizeBluetoothName(device.rawProductName, deviceModel)
                if (name != null) "$LABEL_BLUETOOTH ($name)" else LABEL_BLUETOOTH
            }
            RouteCategory.HEARING_AID -> {
                val name = sanitizeBluetoothName(device.rawProductName, deviceModel)
                if (name != null) "$LABEL_HEARING_AID ($name)" else LABEL_HEARING_AID
            }
            RouteCategory.USB_HEADSET,
            RouteCategory.USB_DEVICE -> LABEL_USB_HEADSET
            RouteCategory.WIRED_HEADSET -> LABEL_WIRED_HEADSET
            RouteCategory.WIRED_HEADPHONES -> LABEL_WIRED_HEADPHONES
            RouteCategory.SPEAKER -> LABEL_SPEAKER
            RouteCategory.EARPIECE -> LABEL_EARPIECE
        }
    }

    /**
     * Cleans an Android [android.media.AudioDeviceInfo.getProductName] for Bluetooth devices.
     *
     * Filters out blank strings, control characters, generic placeholders, and the phone's
     * own [deviceModel] (Android API 26-30 often reports `Build.MODEL` as the product name
     * for SCO devices). Truncates long car head-unit names for compact UI display.
     */
    fun sanitizeBluetoothName(rawName: String?, deviceModel: String?): String? {
        if (rawName.isNullOrBlank()) return null

        val cleaned = buildString(rawName.length) {
            var lastWasSpace = false
            for (ch in rawName) {
                if (ch.isISOControl()) continue
                if (ch.isWhitespace()) {
                    if (!lastWasSpace && isNotEmpty()) {
                        append(' ')
                        lastWasSpace = true
                    }
                } else {
                    append(ch)
                    lastWasSpace = false
                }
            }
        }.trim()

        if (cleaned.isEmpty()) return null
        if (cleaned.equals(LABEL_BLUETOOTH, ignoreCase = true)) return null
        if (cleaned.equals("BT", ignoreCase = true)) return null
        if (cleaned.equals("Phone", ignoreCase = true)) return null
        if (cleaned.equals("Android", ignoreCase = true)) return null
        if (!deviceModel.isNullOrBlank() && cleaned.equals(deviceModel.trim(), ignoreCase = true)) {
            return null
        }

        return if (cleaned.length > MAX_BLUETOOTH_NAME_LENGTH) {
            cleaned.substring(0, MAX_BLUETOOTH_NAME_LENGTH - 1).trimEnd() + "…"
        } else {
            cleaned
        }
    }

    /**
     * Returns true when [mode] represents an active or ringing cellular phone call.
     *
     * CallAudio must never overwrite a telephony mode back to `MODE_NORMAL` when
     * yielding or stopping, as doing so can break an active cellular phone call.
     */
    fun isTelephonyAudioMode(mode: Int, sdkInt: Int): Boolean {
        if (mode == MODE_RINGTONE || mode == MODE_IN_CALL) return true
        if (sdkInt >= 30 && mode == MODE_CALL_SCREENING) return true
        if (sdkInt >= 33 && mode == MODE_CALL_REDIRECT) return true
        return false
    }
}
