package dev.t3talk.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioControllerTest {

    private val speaker = RouteDevice(id = 1, category = RouteCategory.SPEAKER, rawProductName = "Pixel 9")
    private val earpiece = RouteDevice(id = 2, category = RouteCategory.EARPIECE, rawProductName = "Pixel 9")
    private val wiredHeadset = RouteDevice(id = 3, category = RouteCategory.WIRED_HEADSET, rawProductName = "Wired")
    private val carBt = RouteDevice(id = 4, category = RouteCategory.BLUETOOTH_SCO, rawProductName = "VW Golf")
    private val bleBuds = RouteDevice(id = 5, category = RouteCategory.BLUETOOTH_BLE, rawProductName = "Buds Pro")

    private class FakePlatform(
        override val sdkInt: Int = 35,
        override val deviceModel: String? = "Pixel 9",
        override val usesModernCommunicationApi: Boolean = sdkInt >= 31,
    ) : CallAudioPlatform {
        var available: Boolean = true
        var currentMode: Int = CallAudioController.MODE_NORMAL
        var focusGranted: Boolean = true
        var focusActive: Boolean = false
        var focusAbandonCount: Int = 0
        var listenersRegistered: Boolean = false

        var modernDevices: MutableList<RouteDevice> = mutableListOf()
        var activeModernDevice: RouteDevice? = null
        var acceptModernDevice: (Int) -> Boolean = { true }
        var syncConfirmBluetooth: Boolean = false
        val setCommunicationDeviceCalls = mutableListOf<Int>()
        var clearCommunicationDeviceCount: Int = 0

        var legacyDevices: MutableList<RouteDevice> = mutableListOf()
        var speakerphoneOn: Boolean = false
        var legacyScoOn: Boolean = false
        var startScoSucceeds: Boolean = true
        var startScoCount: Int = 0
        var stopScoCount: Int = 0

        private var onFocusChangeCb: ((AudioFocusEvent) -> Unit)? = null
        val capturedFocusCallbacks = mutableListOf<(AudioFocusEvent) -> Unit>()
        private var onDevicesAddedCb: ((List<RouteDevice>) -> Unit)? = null
        private var onDevicesRemovedCb: ((List<RouteDevice>) -> Unit)? = null
        private var onCommDeviceChangedCb: ((RouteDevice?) -> Unit)? = null
        private var onModeChangedCb: ((Int) -> Unit)? = null
        private var onLegacyScoChangedCb: ((LegacyScoEvent, Boolean) -> Unit)? = null

        data class ScheduledTask(val delayMs: Long, val task: Runnable)
        val scheduledTasks = mutableListOf<ScheduledTask>()

        override fun isAvailable(): Boolean = available
        override fun getAudioMode(): Int = currentMode
        override fun setAudioMode(mode: Int) {
            currentMode = mode
        }

        override fun requestTransientVoiceFocus(onFocusChange: (AudioFocusEvent) -> Unit): Boolean {
            if (!focusGranted) return false
            focusActive = true
            onFocusChangeCb = onFocusChange
            capturedFocusCallbacks.add(onFocusChange)
            return true
        }

        override fun abandonAudioFocus() {
            focusActive = false
            onFocusChangeCb = null
            focusAbandonCount++
        }

        override fun registerPlatformListeners(
            onDevicesAdded: (List<RouteDevice>) -> Unit,
            onDevicesRemoved: (List<RouteDevice>) -> Unit,
            onCommunicationDeviceChanged: (RouteDevice?) -> Unit,
            onModeChanged: (Int) -> Unit,
            onLegacyScoChanged: (LegacyScoEvent, Boolean) -> Unit,
        ) {
            listenersRegistered = true
            onDevicesAddedCb = onDevicesAdded
            onDevicesRemovedCb = onDevicesRemoved
            onCommDeviceChangedCb = onCommunicationDeviceChanged
            onModeChangedCb = onModeChanged
            onLegacyScoChangedCb = onLegacyScoChanged
        }

        override fun unregisterPlatformListeners() {
            listenersRegistered = false
            onDevicesAddedCb = null
            onDevicesRemovedCb = null
            onCommDeviceChangedCb = null
            onModeChangedCb = null
            onLegacyScoChangedCb = null
        }

        override fun getAvailableCommunicationDevices(): List<RouteDevice> = modernDevices.toList()
        override fun getActiveCommunicationDevice(): RouteDevice? = activeModernDevice

        override fun setCommunicationDevice(deviceId: Int): Boolean {
            setCommunicationDeviceCalls.add(deviceId)
            if (!acceptModernDevice(deviceId)) return false
            val target = modernDevices.firstOrNull { it.id == deviceId } ?: return false
            if (!target.category.isBluetooth || syncConfirmBluetooth) {
                activeModernDevice = target
            }
            return true
        }

        override fun clearCommunicationDevice() {
            activeModernDevice = null
            clearCommunicationDeviceCount++
        }

        override fun getLegacyOutputDevices(): List<RouteDevice> = legacyDevices.toList()
        override fun isLegacySpeakerphoneOn(): Boolean = speakerphoneOn
        override fun setLegacySpeakerphoneOn(on: Boolean) {
            speakerphoneOn = on
        }

        override fun startLegacyBluetoothSco(): Boolean {
            startScoCount++
            if (!startScoSucceeds) return false
            legacyScoOn = true
            return true
        }

        override fun stopLegacyBluetoothSco() {
            stopScoCount++
            legacyScoOn = false
        }

        override fun isLegacyBluetoothScoOn(): Boolean = legacyScoOn

        override fun postDelayed(delayMs: Long, task: Runnable) {
            scheduledTasks.add(ScheduledTask(delayMs, task))
        }

        override fun cancelCallback(task: Runnable) {
            scheduledTasks.removeAll { it.task === task }
        }

        fun emitFocus(event: AudioFocusEvent) {
            onFocusChangeCb?.invoke(event)
        }

        fun emitMode(mode: Int) {
            currentMode = mode
            onModeChangedCb?.invoke(mode)
        }

        fun emitDevicesAdded(devices: List<RouteDevice>) {
            onDevicesAddedCb?.invoke(devices)
        }

        fun emitDevicesRemoved(devices: List<RouteDevice>) {
            onDevicesRemovedCb?.invoke(devices)
        }

        fun emitCommunicationDeviceChanged(device: RouteDevice?) {
            activeModernDevice = device
            onCommDeviceChangedCb?.invoke(device)
        }

        fun emitLegacySco(event: LegacyScoEvent, sticky: Boolean = false) {
            onLegacyScoChangedCb?.invoke(event, sticky)
        }

        fun runPendingTimers() {
            val copy = scheduledTasks.toList()
            scheduledTasks.clear()
            copy.forEach { it.task.run() }
        }
    }

    @Test
    fun api35StartsInCommunicationWithSpeakerDefaultAndTogglesToEarpiece() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker)
        }
        val routes = mutableListOf<String>()
        var focusLostCount = 0

        val controller = CallAudioController(platform, { routes.add(it) }, { focusLostCount++ })

        // Safe no-ops before start.
        controller.toggleSpeaker()
        controller.stop()
        assertEquals(emptyList<String>(), routes)

        controller.start()
        assertEquals(CallAudioController.MODE_IN_COMMUNICATION, platform.currentMode)
        assertTrue(platform.focusActive)
        assertTrue(platform.listenersRegistered)
        assertEquals(speaker, platform.activeModernDevice)
        assertEquals(listOf("Lautsprecher"), routes)

        // Idempotent second start does nothing.
        controller.start()
        assertEquals(listOf("Lautsprecher"), routes)

        // Toggle speaker -> earpiece -> speaker.
        controller.toggleSpeaker()
        assertEquals(earpiece, platform.activeModernDevice)
        assertEquals(listOf("Lautsprecher", "Hörer"), routes)

        controller.toggleSpeaker()
        assertEquals(speaker, platform.activeModernDevice)
        assertEquals(listOf("Lautsprecher", "Hörer", "Lautsprecher"), routes)

        // Stop restores mode, clears route, abandons focus.
        controller.stop()
        assertEquals(CallAudioController.MODE_NORMAL, platform.currentMode)
        assertFalse(platform.focusActive)
        assertFalse(platform.listenersRegistered)
        assertEquals(1, platform.clearCommunicationDeviceCount)
        assertEquals(1, platform.focusAbandonCount)
        assertEquals(0, focusLostCount)

        // Safe idempotent second stop.
        controller.stop()
        assertEquals(1, platform.focusAbandonCount)
    }

    @Test
    fun api35CarBluetoothAsyncHandshakeAndHotplugLifecycle() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker, carBt)
            syncConfirmBluetooth = false
        }
        val routes = mutableListOf<String>()
        val controller = CallAudioController(platform, { routes.add(it) }, {})

        controller.start()
        assertEquals(listOf(carBt.id), platform.setCommunicationDeviceCalls)
        assertEquals(listOf("Bluetooth (VW Golf)"), routes)
        assertEquals(1, platform.scheduledTasks.size)

        // Initial AudioDeviceCallback burst must NOT re-issue setCommunicationDevice while BT is connecting.
        platform.emitDevicesAdded(listOf(earpiece, speaker, carBt))
        assertEquals(listOf(carBt.id), platform.setCommunicationDeviceCalls)

        // Car HFP confirms connection -> watchdog cancelled.
        platform.emitCommunicationDeviceChanged(carBt)
        assertTrue(platform.scheduledTasks.isEmpty())
        assertEquals(listOf("Bluetooth (VW Golf)"), routes)

        // toggleSpeaker while on Car BT keeps Car BT intact.
        controller.toggleSpeaker()
        assertEquals(listOf(carBt.id), platform.setCommunicationDeviceCalls)
        assertEquals(listOf("Bluetooth (VW Golf)"), routes)

        // Turn off car ignition -> BT removed -> seamless fallback to hands-free Lautsprecher.
        platform.modernDevices.remove(carBt)
        platform.activeModernDevice = null
        platform.emitDevicesRemoved(listOf(carBt))
        assertEquals(speaker, platform.activeModernDevice)
        assertEquals(listOf("Bluetooth (VW Golf)", "Lautsprecher"), routes)

        // Walk back into car / connect BLE buds mid-call -> switches automatically.
        platform.modernDevices.add(bleBuds)
        platform.syncConfirmBluetooth = true
        platform.emitDevicesAdded(listOf(bleBuds))
        assertEquals(bleBuds, platform.activeModernDevice)
        assertEquals(listOf("Bluetooth (VW Golf)", "Lautsprecher", "Bluetooth (Buds Pro)"), routes)

        controller.stop()
    }

    @Test
    fun api35CarBluetoothHandshakeTimeoutFallsBackToSpeakerAndRetriesOnReconnect() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker, carBt)
            syncConfirmBluetooth = false
        }
        val routes = mutableListOf<String>()
        val controller = CallAudioController(platform, { routes.add(it) }, {})

        controller.start()
        assertEquals(listOf("Bluetooth (VW Golf)"), routes)
        assertEquals(1, platform.scheduledTasks.size)
        assertEquals(CallAudioController.BLUETOOTH_CONNECT_TIMEOUT_MS, platform.scheduledTasks.first().delayMs)

        // Car head unit stalls SCO for 4 seconds -> watchdog fires -> falls back to Lautsprecher.
        platform.runPendingTimers()
        assertEquals(speaker, platform.activeModernDevice)
        assertEquals(listOf("Bluetooth (VW Golf)", "Lautsprecher"), routes)

        // Because BT failed and we fell back to phone, toggleSpeaker now works cleanly!
        controller.toggleSpeaker()
        assertEquals(earpiece, platform.activeModernDevice)
        assertEquals(listOf("Bluetooth (VW Golf)", "Lautsprecher", "Hörer"), routes)

        // User reconnects car BT -> failure cleared and car BT connects cleanly.
        platform.syncConfirmBluetooth = true
        platform.emitDevicesAdded(listOf(carBt))
        assertEquals(carBt, platform.activeModernDevice)
        assertEquals(
            listOf("Bluetooth (VW Golf)", "Lautsprecher", "Hörer", "Bluetooth (VW Golf)"),
            routes,
        )

        controller.stop()
    }

    @Test
    fun api35BluetoothRejectedImmediatelyFallsBackToWiredHeadset() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker, wiredHeadset, carBt)
            acceptModernDevice = { id -> id != carBt.id }
        }
        val routes = mutableListOf<String>()
        val controller = CallAudioController(platform, { routes.add(it) }, {})

        controller.start()
        assertEquals(listOf(carBt.id, wiredHeadset.id), platform.setCommunicationDeviceCalls)
        assertEquals(wiredHeadset, platform.activeModernDevice)
        assertEquals(listOf("Headset"), routes)

        controller.stop()
    }

    @Test
    fun api35SystemOverrideToEarpieceReappliesBoundedTimesThenReportsTruthfully() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker)
        }
        val routes = mutableListOf<String>()
        val controller = CallAudioController(platform, { routes.add(it) }, {})

        controller.start()
        assertEquals(listOf("Lautsprecher"), routes)

        // Attempt 1: system forces earpiece -> debounced reapply restores speaker.
        platform.emitCommunicationDeviceChanged(earpiece)
        assertEquals(1, platform.scheduledTasks.size)
        assertEquals(CallAudioController.ROUTE_REAPPLY_DELAY_MS, platform.scheduledTasks.first().delayMs)
        platform.runPendingTimers()
        assertEquals(speaker, platform.activeModernDevice)

        // Attempt 2: system forces earpiece again -> second reapply.
        platform.emitCommunicationDeviceChanged(earpiece)
        platform.runPendingTimers()
        assertEquals(speaker, platform.activeModernDevice)

        // Attempt 3 (exceeds MAX_ROUTE_REAPPLY_ATTEMPTS=2): stops retrying and reports actual route.
        platform.emitCommunicationDeviceChanged(earpiece)
        assertTrue(platform.scheduledTasks.isEmpty())
        assertEquals(listOf("Lautsprecher", "Hörer"), routes)

        controller.stop()
    }

    @Test
    fun incomingPhoneCallDeduplicatesFocusLostAndNeverClobbersTelephonyModeOnReentrantStop() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker, carBt)
            syncConfirmBluetooth = true
        }
        var focusLostCount = 0
        lateinit var controller: CallAudioController
        controller = CallAudioController(
            platform = platform,
            onRoute = {},
            onFocusLost = {
                focusLostCount++
                // Re-entrant stop from inside onFocusLost (typical parent service behavior).
                controller.stop()
            },
        )

        controller.start()
        assertEquals(CallAudioController.MODE_IN_COMMUNICATION, platform.currentMode)

        // Car navigation ducking must NOT drop the call.
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(0, focusLostCount)
        assertTrue(platform.focusActive)

        // Cellular phone call rings: Android shifts mode to MODE_RINGTONE and revokes focus.
        platform.emitMode(1) // MODE_RINGTONE
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT)

        assertEquals(1, focusLostCount)
        assertFalse(platform.focusActive)
        assertFalse(platform.listenersRegistered)
        // Crucial: MODE_RINGTONE must NOT be overwritten with MODE_NORMAL!
        assertEquals(1, platform.currentMode)
    }

    @Test
    fun navigationDuckingPreservesRouteAndNotifiesPauseThenRestore() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker, carBt)
            syncConfirmBluetooth = true
        }
        val routes = mutableListOf<String>()
        val navigationEvents = mutableListOf<Boolean>()
        var focusLostCount = 0

        val controller = CallAudioController(
            platform = platform,
            onRoute = { routes.add(it) },
            onFocusLost = { focusLostCount++ },
            onNavigation = { navigationEvents.add(it) },
        )

        controller.start()
        assertEquals(carBt, platform.activeModernDevice)
        assertEquals(listOf("Bluetooth (VW Golf)"), routes)

        // Google Maps starts turn-by-turn instruction (can duck) -> pause, keep route & call alive.
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(listOf(true), navigationEvents)
        assertEquals(0, focusLostCount)
        assertEquals(0, platform.clearCommunicationDeviceCount)
        assertEquals(carBt, platform.activeModernDevice)
        assertEquals(CallAudioController.MODE_IN_COMMUNICATION, platform.currentMode)
        assertTrue(platform.focusActive)

        // Instruction ends -> restore, route preserved without churn.
        platform.emitFocus(AudioFocusEvent.GAIN)
        assertEquals(listOf(true, false), navigationEvents)
        assertEquals(0, focusLostCount)
        assertEquals(carBt, platform.activeModernDevice)
        assertEquals(listOf(carBt.id), platform.setCommunicationDeviceCalls)
        assertEquals(listOf("Bluetooth (VW Golf)"), routes)

        // Second navigation instruction later in the same call works cleanly too.
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        platform.emitFocus(AudioFocusEvent.GAIN)
        assertEquals(listOf(true, false, true, false), navigationEvents)

        controller.stop()
    }

    @Test
    fun transientFocusLossWithoutTelephonyPreservesRouteAndRestoresOnGain() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker)
        }
        val navigationEvents = mutableListOf<Boolean>()
        var focusLostCount = 0
        val controller = CallAudioController(
            platform = platform,
            onRoute = {},
            onFocusLost = { focusLostCount++ },
            onNavigation = { navigationEvents.add(it) },
        )

        controller.start()
        assertEquals(speaker, platform.activeModernDevice)

        // Non-telephony LOSS_TRANSIENT (e.g. Google Maps / TTS prompt) pauses without dropping call.
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT)
        assertEquals(listOf(true), navigationEvents)
        assertEquals(0, focusLostCount)
        assertEquals(0, platform.clearCommunicationDeviceCount)
        assertEquals(speaker, platform.activeModernDevice)
        assertEquals(CallAudioController.MODE_IN_COMMUNICATION, platform.currentMode)

        // Even if the prompt app briefly reset audio mode to NORMAL before abandoning focus,
        // GAIN restores MODE_IN_COMMUNICATION and signals restore=false.
        platform.currentMode = CallAudioController.MODE_NORMAL
        platform.emitFocus(AudioFocusEvent.GAIN)
        assertEquals(listOf(true, false), navigationEvents)
        assertEquals(0, focusLostCount)
        assertEquals(CallAudioController.MODE_IN_COMMUNICATION, platform.currentMode)
        assertEquals(speaker, platform.activeModernDevice)

        controller.stop()
    }

    @Test
    fun navigationEventsAreDeduplicatedAcrossRepeatedLossAndGain() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker)
        }
        val navigationEvents = mutableListOf<Boolean>()
        val controller = CallAudioController(
            platform = platform,
            onRoute = {},
            onFocusLost = {},
            onNavigation = { navigationEvents.add(it) },
        )

        controller.start()

        // Spurious GAIN when not paused does not emit false.
        platform.emitFocus(AudioFocusEvent.GAIN)
        assertEquals(emptyList<Boolean>(), navigationEvents)

        // Repeated transient/ducking losses emit pause=true only once.
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT)
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(listOf(true), navigationEvents)

        // Repeated GAIN emits restore=false only once.
        platform.emitFocus(AudioFocusEvent.GAIN)
        platform.emitFocus(AudioFocusEvent.GAIN)
        assertEquals(listOf(true, false), navigationEvents)

        controller.stop()
    }

    @Test
    fun incomingPhoneCallModesInterruptAndNeverRestoreStaleRoutesOnGain() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker, carBt)
            syncConfirmBluetooth = true
        }
        val navigationEvents = mutableListOf<Boolean>()
        var focusLostCount = 0
        val controller = CallAudioController(
            platform = platform,
            onRoute = {},
            onFocusLost = { focusLostCount++ },
            onNavigation = { navigationEvents.add(it) },
        )

        controller.start()
        assertEquals(carBt, platform.activeModernDevice)

        // Active navigation pause when a cellular phone call starts ringing.
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(listOf(true), navigationEvents)

        // Incoming cellular call shifts to MODE_RINGTONE -> yields route & invokes onFocusLost(),
        // without falsely unmuting navigation.
        platform.emitMode(1) // MODE_RINGTONE
        assertEquals(1, focusLostCount)
        assertEquals(1, platform.clearCommunicationDeviceCount)
        assertNull(platform.activeModernDevice)
        assertEquals(listOf(true), navigationEvents)

        // Follow-up focus loss and MODE_IN_CALL / MODE_CALL_REDIRECT do not double-fire anything.
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT)
        platform.emitMode(2) // MODE_IN_CALL
        platform.emitMode(5) // MODE_CALL_REDIRECT
        assertEquals(1, focusLostCount)
        assertEquals(1, platform.clearCommunicationDeviceCount)
        assertEquals(listOf(true), navigationEvents)

        // Cellular call finishes and Android grants focus back before stop() -> must NOT restore
        // stale route or emit stale onNavigation(false).
        platform.currentMode = CallAudioController.MODE_NORMAL
        platform.emitFocus(AudioFocusEvent.GAIN)
        assertEquals(CallAudioController.MODE_NORMAL, platform.currentMode)
        assertNull(platform.activeModernDevice)
        assertEquals(listOf(carBt.id), platform.setCommunicationDeviceCalls)
        assertEquals(listOf(true), navigationEvents)

        controller.stop()
        assertEquals(1, platform.clearCommunicationDeviceCount)
    }

    @Test
    fun permanentFocusLossTriggersOnFocusLostAndNeverRestoresStaleRoutesOnGain() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker, carBt)
            syncConfirmBluetooth = true
        }
        val navigationEvents = mutableListOf<Boolean>()
        var focusLostCount = 0
        val controller = CallAudioController(
            platform = platform,
            onRoute = {},
            onFocusLost = { focusLostCount++ },
            onNavigation = { navigationEvents.add(it) },
        )

        controller.start()
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(listOf(true), navigationEvents)

        // Permanent AUDIOFOCUS_LOSS drops the call and releases the route.
        platform.emitFocus(AudioFocusEvent.LOSS)
        assertEquals(1, focusLostCount)
        assertEquals(1, platform.clearCommunicationDeviceCount)
        assertNull(platform.activeModernDevice)
        assertEquals(listOf(true), navigationEvents)

        // Subsequent focus, hotplug, or toggle events must NOT restore routes or emit navigation.
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT)
        platform.emitFocus(AudioFocusEvent.GAIN)
        platform.emitDevicesAdded(listOf(wiredHeadset))
        controller.toggleSpeaker()
        assertNull(platform.activeModernDevice)
        assertEquals(listOf(carBt.id), platform.setCommunicationDeviceCalls)
        assertEquals(listOf(true), navigationEvents)
        assertEquals(1, focusLostCount)

        controller.stop()
        assertEquals(CallAudioController.MODE_NORMAL, platform.currentMode)
        assertEquals(1, platform.clearCommunicationDeviceCount)
        assertEquals(1, platform.focusAbandonCount)
    }

    @Test
    fun legacyApi30NavigationPreservesScoWhileIncomingPhoneCallInterruptsWithoutStaleRestore() {
        val platform = FakePlatform(sdkInt = 30).apply {
            legacyDevices = mutableListOf(earpiece, speaker, carBt)
            speakerphoneOn = false
        }
        val navigationEvents = mutableListOf<Boolean>()
        var focusLostCount = 0
        val controller = CallAudioController(
            platform = platform,
            onRoute = {},
            onFocusLost = { focusLostCount++ },
            onNavigation = { navigationEvents.add(it) },
        )

        controller.start()
        platform.emitLegacySco(LegacyScoEvent.CONNECTED)
        assertTrue(platform.legacyScoOn)

        // Navigation prompt on legacy API preserves SCO and signals pause/restore.
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(listOf(true), navigationEvents)
        assertTrue(platform.legacyScoOn)
        assertEquals(0, platform.stopScoCount)
        assertEquals(0, focusLostCount)

        platform.emitFocus(AudioFocusEvent.GAIN)
        assertEquals(listOf(true, false), navigationEvents)
        assertTrue(platform.legacyScoOn)
        assertEquals(1, platform.startScoCount)

        // Incoming cellular phone call on API 30 (no OnModeChangedListener): mode shifts to
        // MODE_RINGTONE and LOSS_TRANSIENT arrives -> must call onFocusLost(), NOT onNavigation().
        platform.currentMode = 1 // MODE_RINGTONE
        platform.emitFocus(AudioFocusEvent.LOSS_TRANSIENT)
        assertEquals(1, focusLostCount)
        assertEquals(listOf(true, false), navigationEvents)
        assertFalse(platform.legacyScoOn)
        assertEquals(1, platform.stopScoCount)
        assertEquals(1, platform.currentMode)

        // Phone call ends -> GAIN must NOT restart SCO or set MODE_IN_COMMUNICATION.
        platform.currentMode = CallAudioController.MODE_NORMAL
        platform.emitFocus(AudioFocusEvent.GAIN)
        assertEquals(CallAudioController.MODE_NORMAL, platform.currentMode)
        assertFalse(platform.legacyScoOn)
        assertEquals(1, platform.startScoCount)
        assertEquals(listOf(true, false), navigationEvents)

        controller.stop()
        assertEquals(1, platform.stopScoCount)
    }

    @Test
    fun staleFocusCallbacksAfterStopAndRestartAreIgnored() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker)
        }
        val navigationEvents = mutableListOf<Boolean>()
        var focusLostCount = 0
        val controller = CallAudioController(
            platform = platform,
            onRoute = {},
            onFocusLost = { focusLostCount++ },
            onNavigation = { navigationEvents.add(it) },
        )

        controller.start()
        val session1Callback = platform.capturedFocusCallbacks.last()

        // Pause for navigation, then stop before GAIN arrives.
        session1Callback(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(listOf(true), navigationEvents)
        controller.stop()
        assertEquals(listOf(true), navigationEvents)

        // Stale callbacks from session 1 after stop are ignored.
        session1Callback(AudioFocusEvent.GAIN)
        session1Callback(AudioFocusEvent.LOSS_TRANSIENT)
        session1Callback(AudioFocusEvent.LOSS)
        assertEquals(listOf(true), navigationEvents)
        assertEquals(0, focusLostCount)
        assertEquals(CallAudioController.MODE_NORMAL, platform.currentMode)

        // Start a fresh session 2 -> stale callbacks from session 1 still cannot interfere.
        controller.start()
        val session2Callback = platform.capturedFocusCallbacks.last()
        session1Callback(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        session1Callback(AudioFocusEvent.GAIN)
        session1Callback(AudioFocusEvent.LOSS)
        assertEquals(listOf(true), navigationEvents)
        assertEquals(0, focusLostCount)
        assertEquals(speaker, platform.activeModernDevice)

        // Session 2 starts unpaused, so spurious GAIN does nothing; real cycle works cleanly.
        session2Callback(AudioFocusEvent.GAIN)
        assertEquals(listOf(true), navigationEvents)
        session2Callback(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        session2Callback(AudioFocusEvent.GAIN)
        assertEquals(listOf(true, true, false), navigationEvents)

        controller.stop()
    }

    @Test
    fun reentrantStopFromOnNavigationPreventsStaleCallbacks() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker)
        }
        val navigationEvents = mutableListOf<Boolean>()
        lateinit var controller: CallAudioController
        controller = CallAudioController(
            platform = platform,
            onRoute = {},
            onFocusLost = {},
            onNavigation = { paused ->
                navigationEvents.add(paused)
                if (paused) {
                    controller.stop()
                }
            },
        )

        controller.start()
        val focusCb = platform.capturedFocusCallbacks.last()
        focusCb(AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
        focusCb(AudioFocusEvent.GAIN)

        assertEquals(listOf(true), navigationEvents)
        assertFalse(platform.focusActive)
        assertFalse(platform.listenersRegistered)
        assertEquals(CallAudioController.MODE_NORMAL, platform.currentMode)
    }

    @Test
    fun startRefusedDuringActivePhoneCallLeavesModeUntouchedAndCallsOnFocusLost() {
        val platform = FakePlatform(sdkInt = 35).apply {
            currentMode = 2 // MODE_IN_CALL
            modernDevices = mutableListOf(earpiece, speaker)
        }
        var focusLostCount = 0
        val controller = CallAudioController(platform, {}, { focusLostCount++ })

        controller.start()
        assertEquals(1, focusLostCount)
        assertEquals(2, platform.currentMode)
        assertFalse(platform.listenersRegistered)
        assertFalse(platform.focusActive)
    }

    @Test
    fun legacyApi30ScoLifecycleIgnoresStickyDisconnectAndRestoresPreCallState() {
        val platform = FakePlatform(sdkInt = 30).apply {
            legacyDevices = mutableListOf(earpiece, speaker, carBt)
            speakerphoneOn = false
        }
        val routes = mutableListOf<String>()
        val controller = CallAudioController(platform, { routes.add(it) }, {})

        controller.start()
        assertEquals(CallAudioController.MODE_IN_COMMUNICATION, platform.currentMode)
        assertEquals(1, platform.startScoCount)
        assertTrue(platform.legacyScoOn)
        assertFalse(platform.speakerphoneOn)
        assertEquals(listOf("Bluetooth (VW Golf)"), routes)

        // Initial sticky DISCONNECTED broadcast right on registration must be ignored!
        platform.emitLegacySco(LegacyScoEvent.DISCONNECTED, sticky = true)
        assertTrue(platform.legacyScoOn)
        assertEquals(0, platform.stopScoCount)

        // SCO finishes connecting.
        platform.emitLegacySco(LegacyScoEvent.CONNECTED)
        assertTrue(platform.scheduledTasks.isEmpty())

        // Car disconnects SCO mid-call -> stops SCO and falls back to Lautsprecher!
        platform.legacyDevices.remove(carBt)
        platform.emitLegacySco(LegacyScoEvent.DISCONNECTED, sticky = false)
        assertFalse(platform.legacyScoOn)
        assertTrue(platform.speakerphoneOn)
        assertEquals(listOf("Bluetooth (VW Golf)", "Lautsprecher"), routes)

        // Toggle speaker -> earpiece on legacy API.
        controller.toggleSpeaker()
        assertFalse(platform.speakerphoneOn)
        assertEquals(listOf("Bluetooth (VW Golf)", "Lautsprecher", "Hörer"), routes)

        // Stop restores pre-call speakerphone and audio mode.
        controller.stop()
        assertEquals(CallAudioController.MODE_NORMAL, platform.currentMode)
        assertFalse(platform.speakerphoneOn)
        assertFalse(platform.legacyScoOn)
        assertEquals(1, platform.focusAbandonCount)
    }

    @Test
    fun restartResetsPhonePreferenceBackToSpeakerDefault() {
        val platform = FakePlatform(sdkInt = 35).apply {
            modernDevices = mutableListOf(earpiece, speaker)
        }
        val routes = mutableListOf<String>()
        val controller = CallAudioController(platform, { routes.add(it) }, {})

        controller.start()
        controller.toggleSpeaker()
        assertEquals(listOf("Lautsprecher", "Hörer"), routes)
        controller.stop()

        // New call always starts hands-free on Lautsprecher again.
        controller.start()
        assertEquals(speaker, platform.activeModernDevice)
        assertEquals(listOf("Lautsprecher", "Hörer", "Lautsprecher"), routes)
        controller.stop()
        assertNull(platform.activeModernDevice)
    }
}
