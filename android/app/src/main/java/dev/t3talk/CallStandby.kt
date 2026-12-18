package dev.t3talk

import android.content.Context
import android.net.ConnectivityManager
import android.os.CancellationSignal
import android.os.SystemClock

internal enum class CallStart { STANDARD, LOCAL, INSTANT }

/** Only a fresh API capability enables a network request. Codex prepares locally. */
internal data class CallPlan(
    val api: TalkApi, val network: Long, val voice: String, val speech: Speech,
    val direct: Boolean, val video: Boolean, val instant: Boolean,
) {
    override fun toString() = "CallPlan(video=$video, instant=$instant)"

    companion object {
        fun current(context: Context): CallPlan? {
            val api = Talk.api as? Gateway ?: return null
            val catalog = Talk.catalog ?: return null
            if (Talk.androidVoice || Talk.pairing || catalog.mode !in setOf("api", "chatgpt") ||
                (Talk.speech.model ?: catalog.liveModels.firstOrNull()) != LIVE_12) return null
            val instant = catalog.mode == "api"
            if (instant && !catalog.instantConnect) return null
            val network = runCatching {
                context.getSystemService(ConnectivityManager::class.java).activeNetwork?.networkHandle
            }.getOrNull() ?: return null
            return CallPlan(api, network, Talk.voice, Talk.speech, Talk.projectConversation, catalog.liveVideo, instant)
        }
    }
}

internal interface StandbyPeer : VoicePeer {
    fun prepareOffer(video: Boolean, gather: Boolean, done: (String?) -> Unit)
}

/**
 * Main looper only. A single foreground attempt belongs to one peer, network and configuration.
 * Never wait for speculative work on Start, and never reuse an offer already sent for a ticket.
 */
internal class CallStandby<P : StandbyPeer> {
    class Ready<P>(val peer: P, val sdp: String, val answer: Answer?)
    private class Entry<P>(val peer: P) {
        val cancel = CancellationSignal()
        var deadline = SystemClock.elapsedRealtime() + 90_000
        var offer: String? = null
        var answer: Answer? = null
    }
    private var attempted: CallPlan? = null
    private var slot: Entry<P>? = null
    val occupied get() = slot != null
    val ready get() = slot?.let {
        it.offer != null && attempted?.instant == (it.answer != null) && SystemClock.elapsedRealtime() < it.deadline
    } == true

    fun stage(plan: CallPlan?, create: () -> P) {
        // A redraw or a failed request must not cause repeated preparations.
        if (attempted == plan) return
        clear()
        if (plan == null) return
        attempted = plan
        val current = Entry(create())
        slot = current
        expire(current, 10_000)
        current.peer.prepareOffer(plan.video, plan.instant) { offer ->
            if (slot !== current) return@prepareOffer
            if (offer == null) return@prepareOffer discard()
            if (current.offer != null) return@prepareOffer
            current.offer = offer
            if (!plan.instant) {
                expire(current, current.deadline - SystemClock.elapsedRealtime())
                return@prepareOffer
            }
            // Count the whole HTTP round trip against the lifetime. The phone's wall
            // clock need not agree with the server, including after suspend/resume.
            val start = SystemClock.elapsedRealtime()
            async({ plan.api.prepareConnection(offer, plan.voice, plan.direct, plan.speech, current.cancel) }) { result ->
                if (slot !== current) return@async
                val ticket = result.getOrNull() ?: return@async discard()
                if (ticket.validForMs <= 5000) return@async discard()
                current.deadline = minOf(current.deadline, start + ticket.validForMs.coerceAtMost(90_000) - 5000)
                val remaining = current.deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) return@async discard()
                current.answer = Answer(ticket.sdp, subscription = false)
                expire(current, remaining)
            }
        }
    }

    private fun expire(current: Entry<P>, ms: Long) {
        main.removeCallbacksAndMessages(current)
        main.postAtTime({ if (slot === current) discard() }, current, SystemClock.uptimeMillis() + ms)
    }

    fun take(plan: CallPlan?): Ready<P>? {
        val current = slot
        if (plan == null || plan != attempted || current == null || !ready) {
            clear()
            return null
        }
        main.removeCallbacksAndMessages(current)
        slot = null
        attempted = null
        return Ready(current.peer, checkNotNull(current.offer), current.answer)
    }

    fun clear() {
        attempted = null
        discard()
    }

    private fun discard() {
        val stale = slot ?: return
        slot = null
        main.removeCallbacksAndMessages(stale)
        stale.cancel.cancel()
        stale.peer.shutdown(null)
    }
}
