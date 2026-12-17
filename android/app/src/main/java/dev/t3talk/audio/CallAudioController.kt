package dev.t3talk.audio

/**
 * Pure, Android-independent state machine behind [CallAudio].
 *
 * Isolates all session-lifecycle, audio-focus, telephony-mode, Bluetooth-handshake,
 * speaker/earpiece-toggle, fallback, and deduplication logic so it can be deterministically
 * tested on the JVM without device or emulator dependencies.
 */
internal enum class AudioFocusEvent {
    LOSS,
    LOSS_TRANSIENT,
    LOSS_TRANSIENT_CAN_DUCK,
    GAIN,
}

internal enum class LegacyScoEvent {
    CONNECTED,
    CONNECTING,
    DISCONNECTED,
    ERROR,
}

internal interface CallAudioPlatform {
    val sdkInt: Int
    val deviceModel: String?
    val usesModernCommunicationApi: Boolean

    fun isAvailable(): Boolean
    fun getAudioMode(): Int
    fun setAudioMode(mode: Int)

    fun requestTransientVoiceFocus(onFocusChange: (AudioFocusEvent) -> Unit): Boolean
    fun abandonAudioFocus()

    fun registerPlatformListeners(
        onDevicesAdded: (List<RouteDevice>) -> Unit,
        onDevicesRemoved: (List<RouteDevice>) -> Unit,
        onCommunicationDeviceChanged: (RouteDevice?) -> Unit,
        onModeChanged: (Int) -> Unit,
        onLegacyScoChanged: (LegacyScoEvent, Boolean) -> Unit,
    )

    fun unregisterPlatformListeners()

    // API 31+ communication-device routing
    fun getAvailableCommunicationDevices(): List<RouteDevice>
    fun getActiveCommunicationDevice(): RouteDevice?
    fun setCommunicationDevice(deviceId: Int): Boolean
    fun clearCommunicationDevice()

    // API 26-30 legacy routing (also fallback if API 31+ reports no communication devices)
    fun getLegacyOutputDevices(): List<RouteDevice>
    fun isLegacySpeakerphoneOn(): Boolean
    fun setLegacySpeakerphoneOn(on: Boolean)
    fun startLegacyBluetoothSco(): Boolean
    fun stopLegacyBluetoothSco()
    fun isLegacyBluetoothScoOn(): Boolean

    // Main-thread timer scheduling
    fun postDelayed(delayMs: Long, task: Runnable)
    fun cancelCallback(task: Runnable)
}

internal class CallAudioController(
    private val platform: CallAudioPlatform,
    private val onRoute: (String) -> Unit,
    private val onFocusLost: () -> Unit,
    private val onNavigation: (Boolean) -> Unit = {},
) {
    private enum class ScoState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
    }

    private var active: Boolean = false
    private var sessionId: Long = 0L

    private var phoneOutput: PhoneOutput = PhoneOutput.SPEAKER
    private var savedAudioMode: Int = MODE_NORMAL
    private var savedSpeakerphoneOn: Boolean = false
    private var focusSuspended: Boolean = false
    private var focusLostNotified: Boolean = false
    private var navigationPaused: Boolean = false

    private var scoState: ScoState = ScoState.DISCONNECTED
    private var activeTargetDeviceId: Int? = null
    private var activeTargetCategory: RouteCategory? = null
    private var pendingBluetoothDeviceId: Int? = null
    private var lastReportedRoute: String? = null
    private var reapplyAttempts: Int = 0
    private val failedDeviceIds = mutableSetOf<Int>()

    private var bluetoothTimeoutRunnable: Runnable? = null
    private var routeReapplyRunnable: Runnable? = null

    fun start() {
        if (active) return

        if (!platform.isAvailable()) {
            onFocusLost()
            return
        }

        // Never stomp on an active or ringing cellular phone call.
        if (AudioRoutePolicy.isTelephonyAudioMode(platform.getAudioMode(), platform.sdkInt)) {
            onFocusLost()
            return
        }

        val session = ++sessionId
        phoneOutput = PhoneOutput.SPEAKER
        focusSuspended = false
        focusLostNotified = false
        navigationPaused = false
        scoState = ScoState.DISCONNECTED
        activeTargetDeviceId = null
        activeTargetCategory = null
        pendingBluetoothDeviceId = null
        lastReportedRoute = null
        reapplyAttempts = 0
        failedDeviceIds.clear()

        val granted = platform.requestTransientVoiceFocus { event ->
            handleAudioFocusChange(session, event)
        }
        if (!granted) {
            onFocusLost()
            return
        }

        savedAudioMode = platform.getAudioMode()
        if (!platform.usesModernCommunicationApi) {
            savedSpeakerphoneOn = platform.isLegacySpeakerphoneOn()
        }

        active = true
        platform.setAudioMode(MODE_IN_COMMUNICATION)

        platform.registerPlatformListeners(
            onDevicesAdded = { added -> handleDevicesAdded(session, added) },
            onDevicesRemoved = { removed -> handleDevicesRemoved(session, removed) },
            onCommunicationDeviceChanged = { device -> handleCommunicationDeviceChanged(session, device) },
            onModeChanged = { mode -> handleModeChanged(session, mode) },
            onLegacyScoChanged = { event, isSticky -> handleLegacyScoState(session, event, isSticky) },
        )

        applyRoute(session)
    }

    fun toggleSpeaker() {
        if (!active || focusSuspended) return
        val session = sessionId
        if (AudioRoutePolicy.isTelephonyAudioMode(platform.getAudioMode(), platform.sdkInt)) {
            handleInterruption(session)
            return
        }

        val devices = queryCurrentRouteDevices()
        val next = AudioRoutePolicy.togglePhoneOutput(
            current = phoneOutput,
            devices = devices,
            failedDeviceIds = failedDeviceIds,
        )
        if (next == phoneOutput) return

        phoneOutput = next
        reapplyAttempts = 0
        cancelRouteReapply()
        applyRoute(session)
    }

    fun stop() {
        if (!active) return

        val wasFocusSuspended = focusSuspended
        active = false
        sessionId++
        focusSuspended = false
        focusLostNotified = false
        navigationPaused = false
        cancelPendingRunnables()

        platform.unregisterPlatformListeners()
        releaseRoutingClaim(releaseActiveClaim = !wasFocusSuspended, restoreSpeakerphone = true)
        restoreAudioModeIfSafe()
        platform.abandonAudioFocus()

        failedDeviceIds.clear()
        scoState = ScoState.DISCONNECTED
        pendingBluetoothDeviceId = null
        activeTargetDeviceId = null
        activeTargetCategory = null
        lastReportedRoute = null
        reapplyAttempts = 0
        phoneOutput = PhoneOutput.SPEAKER
    }

    // -------------------------------------------------------------------------
    // Audio Focus & Interruption Handling
    // -------------------------------------------------------------------------

    private fun handleAudioFocusChange(session: Long, event: AudioFocusEvent) {
        if (!active || session != sessionId) return

        when (event) {
            AudioFocusEvent.LOSS -> {
                handleInterruption(session)
            }
            AudioFocusEvent.LOSS_TRANSIENT,
            AudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK -> {
                if (focusSuspended) return
                if (AudioRoutePolicy.isTelephonyAudioMode(platform.getAudioMode(), platform.sdkInt)) {
                    handleInterruption(session)
                    return
                }
                setNavigationPaused(session, paused = true)
            }
            AudioFocusEvent.GAIN -> {
                if (focusSuspended) return
                if (AudioRoutePolicy.isTelephonyAudioMode(platform.getAudioMode(), platform.sdkInt)) {
                    handleInterruption(session)
                    return
                }
                if (navigationPaused) {
                    if (platform.getAudioMode() != MODE_IN_COMMUNICATION) {
                        platform.setAudioMode(MODE_IN_COMMUNICATION)
                    }
                    setNavigationPaused(session, paused = false)
                }
            }
        }
    }

    private fun setNavigationPaused(session: Long, paused: Boolean) {
        if (!active || session != sessionId || focusSuspended) return
        if (navigationPaused == paused) return
        navigationPaused = paused
        onNavigation(paused)
    }

    private fun handleModeChanged(session: Long, mode: Int) {
        if (!active || session != sessionId) return
        if (AudioRoutePolicy.isTelephonyAudioMode(mode, platform.sdkInt)) {
            handleInterruption(session)
        }
    }

    private fun handleInterruption(session: Long) {
        if (!active || session != sessionId) return
        if (focusSuspended) return

        cancelPendingRunnables()
        focusSuspended = true
        navigationPaused = false
        pendingBluetoothDeviceId = null
        activeTargetDeviceId = null
        activeTargetCategory = null
        // Yield BT/communication claim immediately so an incoming phone call gets clean audio,
        // without clobbering MODE_RINGTONE / MODE_IN_CALL.
        releaseRoutingClaim(releaseActiveClaim = true, restoreSpeakerphone = false)

        if (!focusLostNotified) {
            focusLostNotified = true
            onFocusLost()
        }
    }

    private fun restoreAudioModeIfSafe() {
        val currentMode = platform.getAudioMode()
        if (currentMode == MODE_IN_COMMUNICATION) {
            val targetMode = if (AudioRoutePolicy.isTelephonyAudioMode(savedAudioMode, platform.sdkInt)) {
                MODE_NORMAL
            } else {
                savedAudioMode
            }
            platform.setAudioMode(targetMode)
        }
    }

    // -------------------------------------------------------------------------
    // Device Hotplug & Route Application
    // -------------------------------------------------------------------------

    private fun handleDevicesAdded(session: Long, added: List<RouteDevice>) {
        if (!active || session != sessionId || focusSuspended) return
        if (added.isEmpty()) return

        for (device in added) {
            failedDeviceIds.remove(device.id)
        }
        reapplyAttempts = 0
        cancelRouteReapply()
        applyRoute(session)
    }

    private fun handleDevicesRemoved(session: Long, removed: List<RouteDevice>) {
        if (!active || session != sessionId || focusSuspended) return
        if (removed.isEmpty()) return

        for (device in removed) {
            failedDeviceIds.remove(device.id)
            if (pendingBluetoothDeviceId == device.id) {
                pendingBluetoothDeviceId = null
                cancelBluetoothTimeout()
            }
        }
        reapplyAttempts = 0
        cancelRouteReapply()
        applyRoute(session)
    }

    private fun applyRoute(session: Long) {
        if (!active || session != sessionId || focusSuspended) return
        if (AudioRoutePolicy.isTelephonyAudioMode(platform.getAudioMode(), platform.sdkInt)) {
            handleInterruption(session)
            return
        }
        if (platform.usesModernCommunicationApi) {
            applyRouteModern(session)
        } else {
            applyRouteLegacy(session)
        }
    }

    private fun queryCurrentRouteDevices(): List<RouteDevice> {
        if (platform.usesModernCommunicationApi) {
            val modernDevices = platform.getAvailableCommunicationDevices()
            if (modernDevices.isNotEmpty()) return modernDevices
        }
        return platform.getLegacyOutputDevices()
    }

    private fun applyRouteModern(session: Long) {
        val mapped = platform.getAvailableCommunicationDevices()
        if (mapped.isEmpty()) {
            applyRouteLegacy(session)
            return
        }

        val maxAttempts = mapped.size + 1
        for (attempt in 0 until maxAttempts) {
            if (!active || session != sessionId || focusSuspended) return

            val decision = AudioRoutePolicy.selectRoute(
                devices = mapped,
                phoneOutput = phoneOutput,
                failedDeviceIds = failedDeviceIds,
                deviceModel = platform.deviceModel,
            )

            val target = decision.target
            if (target == null) {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
                activeTargetDeviceId = null
                activeTargetCategory = null
                reportRouteIfChanged(session, decision.label)
                return
            }

            val currentComm = platform.getActiveCommunicationDevice()
            if (currentComm != null && currentComm.id == target.id) {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
                activeTargetDeviceId = target.id
                activeTargetCategory = target.category
                reapplyAttempts = 0
                reportRouteIfChanged(session, decision.label)
                return
            }

            // Do not re-issue setCommunicationDevice while an async BT handshake for the same
            // device is already in flight (for example, on the initial AudioDeviceCallback burst).
            if (target.category.isBluetooth && pendingBluetoothDeviceId == target.id) {
                reportRouteIfChanged(session, decision.label)
                return
            }

            val accepted = platform.setCommunicationDevice(target.id)
            if (!accepted) {
                if (target.category.isExternal) {
                    failedDeviceIds.add(target.id)
                    continue
                }
                val fallbackLabel = AudioRoutePolicy.formatRouteLabel(
                    device = currentComm,
                    fallbackPhoneOutput = phoneOutput,
                    deviceModel = platform.deviceModel,
                )
                reportRouteIfChanged(session, fallbackLabel)
                return
            }

            activeTargetDeviceId = target.id
            activeTargetCategory = target.category

            if (target.category.isBluetooth) {
                val nowActive = platform.getActiveCommunicationDevice()
                if (nowActive != null && nowActive.id == target.id) {
                    cancelBluetoothTimeout()
                    pendingBluetoothDeviceId = null
                } else {
                    pendingBluetoothDeviceId = target.id
                    scheduleBluetoothTimeout(session, target.id)
                }
            } else {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
            }

            reportRouteIfChanged(session, decision.label)
            return
        }
    }

    private fun handleCommunicationDeviceChanged(session: Long, device: RouteDevice?) {
        if (!active || session != sessionId || focusSuspended) return
        if (!platform.usesModernCommunicationApi) return
        if (AudioRoutePolicy.isTelephonyAudioMode(platform.getAudioMode(), platform.sdkInt)) {
            handleInterruption(session)
            return
        }

        val pendingBtId = pendingBluetoothDeviceId
        if (pendingBtId != null) {
            if (device != null && device.id == pendingBtId) {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
                reapplyAttempts = 0
                val label = AudioRoutePolicy.formatRouteLabel(device, phoneOutput, platform.deviceModel)
                reportRouteIfChanged(session, label)
                return
            }
            val stillAvailable = platform.getAvailableCommunicationDevices().any { it.id == pendingBtId }
            if (!stillAvailable) {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
                applyRouteModern(session)
            }
            return
        }

        if (device != null && device.id == activeTargetDeviceId) {
            reapplyAttempts = 0
            cancelRouteReapply()
            val label = AudioRoutePolicy.formatRouteLabel(device, phoneOutput, platform.deviceModel)
            reportRouteIfChanged(session, label)
            return
        }

        val mapped = platform.getAvailableCommunicationDevices()
        val desired = AudioRoutePolicy.selectRoute(
            devices = mapped,
            phoneOutput = phoneOutput,
            failedDeviceIds = failedDeviceIds,
            deviceModel = platform.deviceModel,
        )

        if (device != null && desired.target != null && device.id == desired.target.id) {
            activeTargetDeviceId = desired.target.id
            activeTargetCategory = desired.target.category
            reapplyAttempts = 0
            cancelRouteReapply()
            reportRouteIfChanged(session, desired.label)
            return
        }

        if (reapplyAttempts < MAX_ROUTE_REAPPLY_ATTEMPTS) {
            reapplyAttempts++
            scheduleRouteReapply(session)
        } else {
            // Respect the platform's persistent override and report the real active route.
            activeTargetDeviceId = device?.id
            activeTargetCategory = device?.category
            val label = AudioRoutePolicy.formatRouteLabel(device, phoneOutput, platform.deviceModel)
            reportRouteIfChanged(session, label)
        }
    }

    private fun applyRouteLegacy(session: Long) {
        if (!active || session != sessionId || focusSuspended) return

        val devices = platform.getLegacyOutputDevices()
        val decision = AudioRoutePolicy.selectRoute(
            devices = devices,
            phoneOutput = phoneOutput,
            failedDeviceIds = failedDeviceIds,
            deviceModel = platform.deviceModel,
        )

        val target = decision.target
        when (target?.category) {
            RouteCategory.BLUETOOTH_SCO -> {
                if (scoState == ScoState.CONNECTED && activeTargetDeviceId == target.id) {
                    reportRouteIfChanged(session, decision.label)
                    return
                }
                if (scoState == ScoState.CONNECTING && pendingBluetoothDeviceId == target.id) {
                    reportRouteIfChanged(session, decision.label)
                    return
                }
                activeTargetDeviceId = target.id
                activeTargetCategory = RouteCategory.BLUETOOTH_SCO
                pendingBluetoothDeviceId = target.id
                scoState = ScoState.CONNECTING
                platform.setLegacySpeakerphoneOn(false)
                val started = platform.startLegacyBluetoothSco()
                if (!started) {
                    scoState = ScoState.DISCONNECTED
                    pendingBluetoothDeviceId = null
                    failedDeviceIds.add(target.id)
                    stopScoLegacy()
                    applyRouteLegacy(session)
                    return
                }
                scheduleBluetoothTimeout(session, target.id)
                reportRouteIfChanged(session, decision.label)
            }
            RouteCategory.HEARING_AID,
            RouteCategory.USB_HEADSET,
            RouteCategory.WIRED_HEADSET,
            RouteCategory.USB_DEVICE,
            RouteCategory.WIRED_HEADPHONES -> {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
                stopScoLegacy()
                platform.setLegacySpeakerphoneOn(false)
                activeTargetDeviceId = target.id
                activeTargetCategory = target.category
                reportRouteIfChanged(session, decision.label)
            }
            RouteCategory.SPEAKER -> {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
                stopScoLegacy()
                platform.setLegacySpeakerphoneOn(true)
                activeTargetDeviceId = target.id
                activeTargetCategory = RouteCategory.SPEAKER
                reportRouteIfChanged(session, decision.label)
            }
            RouteCategory.EARPIECE -> {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
                stopScoLegacy()
                platform.setLegacySpeakerphoneOn(false)
                activeTargetDeviceId = target.id
                activeTargetCategory = RouteCategory.EARPIECE
                reportRouteIfChanged(session, decision.label)
            }
            RouteCategory.BLUETOOTH_BLE,
            null -> {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
                stopScoLegacy()
                platform.setLegacySpeakerphoneOn(phoneOutput == PhoneOutput.SPEAKER)
                activeTargetDeviceId = null
                activeTargetCategory = if (phoneOutput == PhoneOutput.SPEAKER) {
                    RouteCategory.SPEAKER
                } else {
                    RouteCategory.EARPIECE
                }
                reportRouteIfChanged(session, decision.label)
            }
        }
    }

    private fun handleLegacyScoState(session: Long, event: LegacyScoEvent, isSticky: Boolean) {
        if (!active || session != sessionId || focusSuspended) return
        if (AudioRoutePolicy.isTelephonyAudioMode(platform.getAudioMode(), platform.sdkInt)) {
            handleInterruption(session)
            return
        }

        when (event) {
            LegacyScoEvent.CONNECTED -> {
                cancelBluetoothTimeout()
                scoState = ScoState.CONNECTED
                val btId = pendingBluetoothDeviceId ?: activeTargetDeviceId
                pendingBluetoothDeviceId = null
                val devices = platform.getLegacyOutputDevices()
                val btDevice = devices.firstOrNull { it.id == btId }
                    ?: devices.firstOrNull { it.category == RouteCategory.BLUETOOTH_SCO }
                if (btDevice != null) {
                    activeTargetDeviceId = btDevice.id
                    activeTargetCategory = RouteCategory.BLUETOOTH_SCO
                    val label = AudioRoutePolicy.formatRouteLabel(btDevice, phoneOutput, platform.deviceModel)
                    reportRouteIfChanged(session, label)
                } else {
                    reportRouteIfChanged(session, AudioRoutePolicy.LABEL_BLUETOOTH)
                }
            }
            LegacyScoEvent.CONNECTING -> {
                if (pendingBluetoothDeviceId != null) {
                    scoState = ScoState.CONNECTING
                }
            }
            LegacyScoEvent.DISCONNECTED,
            LegacyScoEvent.ERROR -> {
                if (isSticky && scoState != ScoState.CONNECTED) {
                    return
                }
                val wasConnecting = (scoState == ScoState.CONNECTING)
                val wasConnected = (scoState == ScoState.CONNECTED)
                if (!wasConnecting && !wasConnected) return

                cancelBluetoothTimeout()
                scoState = ScoState.DISCONNECTED
                stopScoLegacy()

                val droppedId = pendingBluetoothDeviceId ?: activeTargetDeviceId
                pendingBluetoothDeviceId = null
                if (droppedId != null && (wasConnecting || platform.getLegacyOutputDevices().any { it.id == droppedId })) {
                    failedDeviceIds.add(droppedId)
                }
                applyRouteLegacy(session)
            }
        }
    }

    private fun stopScoLegacy() {
        val shouldStop = scoState != ScoState.DISCONNECTED ||
            (!AudioRoutePolicy.isTelephonyAudioMode(platform.getAudioMode(), platform.sdkInt) &&
                platform.isLegacyBluetoothScoOn())
        scoState = ScoState.DISCONNECTED
        if (shouldStop) {
            platform.stopLegacyBluetoothSco()
        }
    }

    private fun releaseRoutingClaim(releaseActiveClaim: Boolean, restoreSpeakerphone: Boolean) {
        if (platform.usesModernCommunicationApi) {
            if (releaseActiveClaim) {
                platform.clearCommunicationDevice()
            }
        } else {
            if (releaseActiveClaim) {
                stopScoLegacy()
            }
            if (restoreSpeakerphone && !AudioRoutePolicy.isTelephonyAudioMode(platform.getAudioMode(), platform.sdkInt)) {
                platform.setLegacySpeakerphoneOn(savedSpeakerphoneOn)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Timers & Route Reporting
    // -------------------------------------------------------------------------

    private fun scheduleBluetoothTimeout(session: Long, btDeviceId: Int) {
        cancelBluetoothTimeout()
        val runnable = Runnable {
            bluetoothTimeoutRunnable = null
            if (!active || session != sessionId || focusSuspended) return@Runnable
            if (pendingBluetoothDeviceId != btDeviceId) return@Runnable

            if (platform.usesModernCommunicationApi) {
                val activeComm = platform.getActiveCommunicationDevice()
                if (activeComm != null && activeComm.id == btDeviceId) {
                    pendingBluetoothDeviceId = null
                    return@Runnable
                }
            } else if (scoState == ScoState.CONNECTED) {
                pendingBluetoothDeviceId = null
                return@Runnable
            }

            // Car head unit / headset failed to establish SCO/BLE in time: fall back cleanly.
            pendingBluetoothDeviceId = null
            failedDeviceIds.add(btDeviceId)
            if (!platform.usesModernCommunicationApi) {
                stopScoLegacy()
            }
            applyRoute(session)
        }
        bluetoothTimeoutRunnable = runnable
        platform.postDelayed(BLUETOOTH_CONNECT_TIMEOUT_MS, runnable)
    }

    private fun cancelBluetoothTimeout() {
        bluetoothTimeoutRunnable?.let { platform.cancelCallback(it) }
        bluetoothTimeoutRunnable = null
    }

    private fun scheduleRouteReapply(session: Long) {
        cancelRouteReapply()
        val runnable = Runnable {
            routeReapplyRunnable = null
            if (!active || session != sessionId || focusSuspended) return@Runnable
            applyRoute(session)
        }
        routeReapplyRunnable = runnable
        platform.postDelayed(ROUTE_REAPPLY_DELAY_MS, runnable)
    }

    private fun cancelRouteReapply() {
        routeReapplyRunnable?.let { platform.cancelCallback(it) }
        routeReapplyRunnable = null
    }

    private fun cancelPendingRunnables() {
        cancelBluetoothTimeout()
        cancelRouteReapply()
    }

    private fun reportRouteIfChanged(session: Long, label: String) {
        if (!active || session != sessionId) return
        if (label == lastReportedRoute) return
        lastReportedRoute = label
        onRoute(label)
    }

    internal companion object {
        const val MODE_NORMAL = 0
        const val MODE_IN_COMMUNICATION = 3
        const val BLUETOOTH_CONNECT_TIMEOUT_MS = 4_000L
        const val ROUTE_REAPPLY_DELAY_MS = 150L
        const val MAX_ROUTE_REAPPLY_ATTEMPTS = 2
    }
}
