package dev.t3talk.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRoutePolicyTest {

    private val speaker = RouteDevice(id = 1, category = RouteCategory.SPEAKER, rawProductName = "Pixel 9")
    private val earpiece = RouteDevice(id = 2, category = RouteCategory.EARPIECE, rawProductName = "Pixel 9")
    private val wiredHeadset = RouteDevice(id = 3, category = RouteCategory.WIRED_HEADSET, rawProductName = "Wired")
    private val wiredHeadphones = RouteDevice(id = 4, category = RouteCategory.WIRED_HEADPHONES, rawProductName = "AUX")
    private val usbHeadset = RouteDevice(id = 5, category = RouteCategory.USB_HEADSET, rawProductName = "USB-C")
    private val btScoCar = RouteDevice(id = 6, category = RouteCategory.BLUETOOTH_SCO, rawProductName = "VW Golf")
    private val btBle = RouteDevice(id = 7, category = RouteCategory.BLUETOOTH_BLE, rawProductName = "Pixel Buds Pro 2")
    private val hearingAid = RouteDevice(id = 8, category = RouteCategory.HEARING_AID, rawProductName = "Phonak")

    @Test
    fun defaultsToSpeakerphoneWhenNoHeadsetConnected() {
        val decision = AudioRoutePolicy.selectRoute(
            devices = listOf(earpiece, speaker),
            phoneOutput = PhoneOutput.SPEAKER,
            deviceModel = "Pixel 9",
        )

        assertEquals(speaker, decision.target)
        assertEquals("Lautsprecher", decision.label)
        assertTrue(decision.isUsingPhone)
    }

    @Test
    fun selectsEarpieceWhenPhoneOutputToggledToEarpiece() {
        val decision = AudioRoutePolicy.selectRoute(
            devices = listOf(earpiece, speaker),
            phoneOutput = PhoneOutput.EARPIECE,
            deviceModel = "Pixel 9",
        )

        assertEquals(earpiece, decision.target)
        assertEquals("Hörer", decision.label)
        assertTrue(decision.isUsingPhone)
    }

    @Test
    fun fallsBackToSpeakerOnTabletWithoutEarpiece() {
        val decision = AudioRoutePolicy.selectRoute(
            devices = listOf(speaker),
            phoneOutput = PhoneOutput.EARPIECE,
            deviceModel = "Pixel Tablet",
        )

        assertEquals(speaker, decision.target)
        assertEquals("Lautsprecher", decision.label)
        assertTrue(decision.isUsingPhone)
    }

    @Test
    fun prioritizesBluetoothBleOverScoAndWiredAndSpeaker() {
        val decision = AudioRoutePolicy.selectRoute(
            devices = listOf(speaker, earpiece, wiredHeadset, usbHeadset, btScoCar, btBle),
            phoneOutput = PhoneOutput.SPEAKER,
            deviceModel = "Pixel 9",
        )

        assertEquals(btBle, decision.target)
        assertEquals("Bluetooth (Pixel Buds Pro 2)", decision.label)
        assertFalse(decision.isUsingPhone)
    }

    @Test
    fun prioritizesBluetoothScoCarOverWiredAndUsb() {
        val decision = AudioRoutePolicy.selectRoute(
            devices = listOf(speaker, earpiece, wiredHeadphones, usbHeadset, btScoCar),
            phoneOutput = PhoneOutput.SPEAKER,
            deviceModel = "Pixel 9",
        )

        assertEquals(btScoCar, decision.target)
        assertEquals("Bluetooth (VW Golf)", decision.label)
        assertFalse(decision.isUsingPhone)
    }

    @Test
    fun prioritizesHearingAidOverWiredAndSpeaker() {
        val decision = AudioRoutePolicy.selectRoute(
            devices = listOf(speaker, earpiece, wiredHeadset, hearingAid),
            phoneOutput = PhoneOutput.SPEAKER,
            deviceModel = "Pixel 9",
        )

        assertEquals(hearingAid, decision.target)
        assertEquals("Hörgerät (Phonak)", decision.label)
        assertFalse(decision.isUsingPhone)
    }

    @Test
    fun prioritizesUsbAndWiredHeadsetsAndAuxOverPhoneSpeaker() {
        val usbDecision = AudioRoutePolicy.selectRoute(
            devices = listOf(speaker, earpiece, wiredHeadset, usbHeadset),
            phoneOutput = PhoneOutput.SPEAKER,
        )
        assertEquals(usbHeadset, usbDecision.target)
        assertEquals("USB-Headset", usbDecision.label)
        assertFalse(usbDecision.isUsingPhone)

        val wiredDecision = AudioRoutePolicy.selectRoute(
            devices = listOf(speaker, earpiece, wiredHeadphones, wiredHeadset),
            phoneOutput = PhoneOutput.SPEAKER,
        )
        assertEquals(wiredHeadset, wiredDecision.target)
        assertEquals("Headset", wiredDecision.label)
        assertFalse(wiredDecision.isUsingPhone)

        val auxDecision = AudioRoutePolicy.selectRoute(
            devices = listOf(speaker, earpiece, wiredHeadphones),
            phoneOutput = PhoneOutput.SPEAKER,
        )
        assertEquals(wiredHeadphones, auxDecision.target)
        assertEquals("Kopfhörer", auxDecision.label)
        assertFalse(auxDecision.isUsingPhone)
    }

    @Test
    fun skipsFailedBluetoothAndFallsBackToWiredOrSpeaker() {
        val fallbackToWired = AudioRoutePolicy.selectRoute(
            devices = listOf(speaker, earpiece, wiredHeadset, btScoCar),
            phoneOutput = PhoneOutput.SPEAKER,
            failedDeviceIds = setOf(btScoCar.id),
        )
        assertEquals(wiredHeadset, fallbackToWired.target)
        assertEquals("Headset", fallbackToWired.label)

        val fallbackToSpeaker = AudioRoutePolicy.selectRoute(
            devices = listOf(speaker, earpiece, btScoCar),
            phoneOutput = PhoneOutput.SPEAKER,
            failedDeviceIds = setOf(btScoCar.id),
        )
        assertEquals(speaker, fallbackToSpeaker.target)
        assertEquals("Lautsprecher", fallbackToSpeaker.label)
        assertTrue(fallbackToSpeaker.isUsingPhone)
    }

    @Test
    fun toggleSpeakerSwitchesSpeakerAndEarpieceOnlyWhenUsingPhone() {
        val phoneOnly = listOf(speaker, earpiece)
        assertEquals(
            PhoneOutput.EARPIECE,
            AudioRoutePolicy.togglePhoneOutput(PhoneOutput.SPEAKER, phoneOnly),
        )
        assertEquals(
            PhoneOutput.SPEAKER,
            AudioRoutePolicy.togglePhoneOutput(PhoneOutput.EARPIECE, phoneOnly),
        )

        // External Bluetooth or wired headset active: toggle leaves preference unchanged.
        val withCarBt = listOf(speaker, earpiece, btScoCar)
        assertEquals(
            PhoneOutput.SPEAKER,
            AudioRoutePolicy.togglePhoneOutput(PhoneOutput.SPEAKER, withCarBt),
        )
        val withWired = listOf(speaker, earpiece, wiredHeadset)
        assertEquals(
            PhoneOutput.SPEAKER,
            AudioRoutePolicy.togglePhoneOutput(PhoneOutput.SPEAKER, withWired),
        )

        // If external Bluetooth failed and fell back to phone, toggling speaker/earpiece works.
        assertEquals(
            PhoneOutput.EARPIECE,
            AudioRoutePolicy.togglePhoneOutput(
                current = PhoneOutput.SPEAKER,
                devices = withCarBt,
                failedDeviceIds = setOf(btScoCar.id),
            ),
        )

        // Tablet without earpiece stays on speaker.
        assertEquals(
            PhoneOutput.SPEAKER,
            AudioRoutePolicy.togglePhoneOutput(PhoneOutput.SPEAKER, listOf(speaker)),
        )
    }

    @Test
    fun sanitizesBluetoothNamesAndSuppressesGenericOrPhoneModelNames() {
        assertNull(AudioRoutePolicy.sanitizeBluetoothName(null, "Pixel 9"))
        assertNull(AudioRoutePolicy.sanitizeBluetoothName("   ", "Pixel 9"))
        assertNull(AudioRoutePolicy.sanitizeBluetoothName("Bluetooth", "Pixel 9"))
        assertNull(AudioRoutePolicy.sanitizeBluetoothName("bt", "Pixel 9"))
        assertNull(AudioRoutePolicy.sanitizeBluetoothName("Pixel 9", "Pixel 9"))
        assertNull(AudioRoutePolicy.sanitizeBluetoothName("pixel 9", "Pixel 9"))

        assertEquals(
            "VW Golf",
            AudioRoutePolicy.sanitizeBluetoothName("  VW\t  Golf\u0000 ", "Pixel 9"),
        )

        val longName = "Mercedes-Benz MBUX Handsfree System 2026"
        val sanitized = AudioRoutePolicy.sanitizeBluetoothName(longName, "Pixel 9")!!
        assertTrue(sanitized.length <= 24)
        assertTrue(sanitized.endsWith("…"))

        // Unnamed or model-matching BT device falls back cleanly to plain "Bluetooth".
        val unnamedBt = RouteDevice(id = 9, category = RouteCategory.BLUETOOTH_SCO, rawProductName = "Pixel 9")
        assertEquals(
            "Bluetooth",
            AudioRoutePolicy.formatRouteLabel(unnamedBt, PhoneOutput.SPEAKER, deviceModel = "Pixel 9"),
        )
    }

    @Test
    fun identifiesTelephonyModesAcrossApiLevels() {
        // MODE_NORMAL (0) and MODE_IN_COMMUNICATION (3) are NOT telephony modes.
        assertFalse(AudioRoutePolicy.isTelephonyAudioMode(0, sdkInt = 26))
        assertFalse(AudioRoutePolicy.isTelephonyAudioMode(3, sdkInt = 36))

        // MODE_RINGTONE (1) and MODE_IN_CALL (2) are telephony modes on all API levels.
        assertTrue(AudioRoutePolicy.isTelephonyAudioMode(1, sdkInt = 26))
        assertTrue(AudioRoutePolicy.isTelephonyAudioMode(2, sdkInt = 26))

        // MODE_CALL_SCREENING (4) starts at API 30.
        assertFalse(AudioRoutePolicy.isTelephonyAudioMode(4, sdkInt = 29))
        assertTrue(AudioRoutePolicy.isTelephonyAudioMode(4, sdkInt = 30))

        // MODE_CALL_REDIRECT (5) starts at API 33.
        assertFalse(AudioRoutePolicy.isTelephonyAudioMode(5, sdkInt = 32))
        assertTrue(AudioRoutePolicy.isTelephonyAudioMode(5, sdkInt = 33))
        assertTrue(AudioRoutePolicy.isTelephonyAudioMode(5, sdkInt = 36))
    }
}
