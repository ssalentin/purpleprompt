package dev.t3talk.live

import android.os.CancellationSignal
import dev.t3talk.Speech
import dev.t3talk.VoiceListener

internal data class InstantConfig(
    val keyFingerprint: String,
    val voice: String,
    val direct: Boolean,
    val model: String,
    val speechSignature: String,
    val video: Boolean,
    val standbyIdleSec: Int?,
    val dcid: Int = OpenAiLiveClient.DEFAULT_DCID,
)

internal interface InstantPeerPort {
    fun prepareOffer(
        videoRequested: Boolean,
        dcid: Int?,
        onOffer: (String) -> Unit,
        onError: (String) -> Unit,
    )
    fun discard()
}

internal data class PreparedCall<P : InstantPeerPort>(
    val peer: P,
    val ticket: InstantTicket,
    val config: InstantConfig,
)

internal interface InstantCancellation {
    fun cancel()
}

internal interface InstantExecutor {
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit)
}

internal interface InstantSignalling {
    fun prepare(apiKey: String, sdp: String, config: InstantConfig, speech: Speech, registerCancel: (() -> Unit) -> Unit): InstantTicket
    fun refresh(apiKey: String, ticketId: String, sdp: String, config: InstantConfig, speech: Speech, registerCancel: (() -> Unit) -> Unit): RefreshResult
}

internal enum class InstantStatus {
    OFF,
    IDLE,
    PREPARING,
    READY,
    FAILED,
}

/**
 * Pure state machine managing at most one foreground Instant Connect WebRTC ticket.
 *
 * - Never opens the microphone or camera during preparation.
 * - Refreshes before ticket expiry while foregrounded; handles both HTTP 200 (kept) and
 *   HTTP 201 (replacement ticket).
 * - Discards cleanly on backgrounding (after a brief grace window), configuration changes,
 *   or cancellation so stale tickets can never be applied to a call.
 */
internal class InstantConnectManager<P : InstantPeerPort>(
    private val createPeer: () -> P,
    private val signalling: InstantSignalling,
    private val executor: InstantExecutor,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Any,
    private val cancelScheduled: (token: Any) -> Unit,
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val onStateChanged: (InstantStatus) -> Unit = {},
) {
    private class Staged<P : InstantPeerPort>(
        val peer: P,
        val config: InstantConfig,
        val speech: Speech,
        var offerSdp: String = "",
        var ticket: InstantTicket? = null,
        @Volatile var cancelAction: (() -> Unit)? = null,
        @Volatile var cancelled: Boolean = false,
    ) {
        fun cancel() {
            cancelled = true
            cancelAction?.invoke()
            cancelAction = null
        }

        fun registerCancel(action: () -> Unit) {
            if (cancelled) action() else cancelAction = action
        }
    }

    private var staged: Staged<P>? = null
    private var generation = 0L
    private var refreshTimer: Any? = null
    private var backgroundTimer: Any? = null
    private var currentKey: String? = null
    var enabled = true
        private set
    var status: InstantStatus = InstantStatus.IDLE
        private set

    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        if (!on) {
            discard()
            transition(InstantStatus.OFF)
        } else {
            transition(InstantStatus.IDLE)
        }
    }

    fun warm(apiKey: String, config: InstantConfig, speech: Speech) {
        if (!enabled) {
            transition(InstantStatus.OFF)
            return
        }
        cancelBackgroundTimer()
        val existing = staged
        if (existing != null && existing.config == config) {
            currentKey = apiKey
            val ticket = existing.ticket
            if (ticket != null && nowEpochSec() < ticket.expiresAtEpochSec - MIN_VALIDITY_MARGIN_SEC) {
                transition(InstantStatus.READY)
                return
            }
            if (ticket == null) return // Already preparing for this exact config.
        }
        discard()
        currentKey = apiKey
        val token = ++generation
        val peer = createPeer()
        val entry = Staged(peer, config, speech)
        staged = entry
        transition(InstantStatus.PREPARING)
        peer.prepareOffer(
            videoRequested = config.video,
            dcid = config.dcid,
            onOffer = { sdp ->
                if (generation != token || staged !== entry) return@prepareOffer
                entry.offerSdp = sdp
                executor.run(
                    work = {
                        signalling.prepare(apiKey, sdp, config, speech, entry::registerCancel)
                    },
                    done = { result ->
                        if (generation != token || staged !== entry) return@run
                        result.fold({ ticket ->
                            entry.ticket = ticket
                            transition(InstantStatus.READY)
                            armRefresh(token, entry, ticket)
                        }, {
                            if (staged === entry) {
                                clearStaged(disposePeer = true)
                                transition(InstantStatus.FAILED)
                            }
                        })
                    },
                )
            },
            onError = {
                if (generation != token || staged !== entry) return@prepareOffer
                clearStaged(disposePeer = true)
                transition(InstantStatus.FAILED)
            },
        )
    }

    fun backgrounded() {
        if (staged == null || backgroundTimer != null) return
        val token = generation
        backgroundTimer = schedule(BACKGROUND_GRACE_MS) {
            backgroundTimer = null
            if (generation == token) discard()
        }
    }

    fun foregrounded() {
        cancelBackgroundTimer()
    }

    fun takeIfReady(expectedConfig: InstantConfig): PreparedCall<P>? {
        cancelBackgroundTimer()
        val entry = staged ?: return null
        val ticket = entry.ticket ?: return null
        if (!enabled || entry.config != expectedConfig || nowEpochSec() >= ticket.expiresAtEpochSec - MIN_VALIDITY_MARGIN_SEC) {
            discard()
            return null
        }
        ++generation
        cancelRefreshTimer()
        staged = null
        currentKey = null
        transition(InstantStatus.IDLE)
        return PreparedCall(entry.peer, ticket, entry.config)
    }

    fun discard() {
        ++generation
        cancelBackgroundTimer()
        cancelRefreshTimer()
        clearStaged(disposePeer = true)
        currentKey = null
        transition(if (enabled) InstantStatus.IDLE else InstantStatus.OFF)
    }

    private fun armRefresh(token: Long, entry: Staged<P>, ticket: InstantTicket) {
        cancelRefreshTimer()
        val waitSec = (ticket.expiresAtEpochSec - nowEpochSec() - REFRESH_MARGIN_SEC).coerceAtLeast(MIN_REFRESH_DELAY_SEC)
        refreshTimer = schedule(waitSec * 1000L) {
            refreshTimer = null
            val key = currentKey ?: return@schedule
            if (generation != token || staged !== entry || !enabled) return@schedule
            executor.run(
                work = {
                    signalling.refresh(key, ticket.id, entry.offerSdp, entry.config, entry.speech, entry::registerCancel)
                },
                done = { result ->
                    if (generation != token || staged !== entry) return@run
                    result.fold({ update ->
                        val nextTicket = when (update) {
                            is RefreshResult.Kept -> ticket.copy(expiresAtEpochSec = update.expiresAtEpochSec)
                            is RefreshResult.Replaced -> update.ticket
                        }
                        entry.ticket = nextTicket
                        transition(InstantStatus.READY)
                        armRefresh(token, entry, nextTicket)
                    }, {
                        clearStaged(disposePeer = true)
                        transition(InstantStatus.FAILED)
                    })
                },
            )
        }
    }

    private fun clearStaged(disposePeer: Boolean) {
        val current = staged ?: return
        staged = null
        current.cancel()
        if (disposePeer) current.peer.discard()
    }

    private fun cancelRefreshTimer() {
        refreshTimer?.let(cancelScheduled)
        refreshTimer = null
    }

    private fun cancelBackgroundTimer() {
        backgroundTimer?.let(cancelScheduled)
        backgroundTimer = null
    }

    private fun transition(next: InstantStatus) {
        if (status == next) return
        status = next
        onStateChanged(next)
    }

    companion object {
        const val BACKGROUND_GRACE_MS = 3_000L
        const val REFRESH_MARGIN_SEC = 60L
        const val MIN_VALIDITY_MARGIN_SEC = 15L
        const val MIN_REFRESH_DELAY_SEC = 30L
    }
}

internal fun OpenAiLiveClient.asInstantSignalling(): InstantSignalling = object : InstantSignalling {
    override fun prepare(apiKey: String, sdp: String, config: InstantConfig, speech: Speech, registerCancel: (() -> Unit) -> Unit): InstantTicket {
        val signal = CancellationSignal()
        registerCancel(signal::cancel)
        return prepareConnection(
            apiKey = apiKey,
            sdp = sdp,
            voice = config.voice,
            direct = config.direct,
            speech = speech.copy(model = config.model),
            video = config.video,
            dcid = config.dcid,
            standbyIdleSec = config.standbyIdleSec,
            cancel = signal,
        )
    }

    override fun refresh(apiKey: String, ticketId: String, sdp: String, config: InstantConfig, speech: Speech, registerCancel: (() -> Unit) -> Unit): RefreshResult {
        val signal = CancellationSignal()
        registerCancel(signal::cancel)
        return refreshConnection(
            apiKey = apiKey,
            ticketId = ticketId,
            sdp = sdp,
            voice = config.voice,
            direct = config.direct,
            speech = speech.copy(model = config.model),
            video = config.video,
            dcid = config.dcid,
            standbyIdleSec = config.standbyIdleSec,
            cancel = signal,
        )
    }
}

internal interface ActivatablePeer : InstantPeerPort {
    fun activate(listener: VoiceListener, answerSdp: String)
}
