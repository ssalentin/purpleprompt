package dev.t3talk

import android.os.SystemClock
import dev.t3talk.live.LiveEvent
import dev.t3talk.live.LiveWire
import dev.t3talk.live.TranscriptWindow
import java.util.ArrayDeque

/** Session state, WebRTC callbacks and UI transitions are serialized on the Android main looper. */
internal class LiveCall(
    private val api: TalkApi, private val voice: String,
    private val peerFactory: (VoiceListener) -> VoicePeer,
    private val ready: () -> Unit, private val end: (String?) -> Unit,
    val directMode: Boolean = Talk.forwardAll,
    private val speech: Speech = Talk.speech,
) : VoiceListener {
    private val peer = peerFactory(this)
    private var session = id()
    private var wire: LiveWire? = null
    private val words = TranscriptWindow()
    val jobs = ConversationJobs()
    private val watches = mutableMapOf<ConversationJobs.Key, Watch>()
    private var startedSpeaking = false
    private var inputFrames = 0
    private var interruptedSpeech = false
    var navigation = false
        private set
    private val finishedTurns = linkedMapOf<String, String>()
    private val delegatedTurns = linkedSetOf<String>()
    private var latestTurn: String? = null
    private var anonymousReceipt = -1
    private var subscription = false
    private var questionTarget: Selection? = null
    private var lastDisconnect = 0L
    private var signalCount = 0
    private var ended = false
    private var disconnected = false
    private var pendingSpeech = ArrayDeque<Pair<String?, String>>()
    private var dispatching = 0
    private var lastSpeech = 0L
    private var speakingUntil = 0L
    private var lastSignal = 0L
    private var queued = 0
    private var callReady = false
    var began = 0L
        private set
    var muted = false
        private set
    var route = ""
        set(value) {
            if (value == field) return
            field = value
            applySpeakerBoost()
        }
    val boosted get() = Talk.boost.gain(route) > 1.0
    fun applySpeakerBoost() {
        if (!ended) peer.gain(Talk.boost.gain(route))
    }
    var hint = ""
        private set
    val busy get() = dispatching + watches.size
    val listening get() = callReady && !muted && !navigation && !disconnected
    val status get() = when {
        disconnected -> "Verbinde erneut"
        !callReady -> "Verbinde …"
        navigation -> "Ansage läuft"
        muted -> "Stummgeschaltet"
        SystemClock.elapsedRealtime() < speakingUntil -> "T3 spricht"
        else -> "Ich höre zu"
    }

    fun start() {
        later(34000) { if (!callReady) failed("GPT-Live antwortet nicht. Bitte das Netz prüfen.") }
        peer.connect()
    }

    private fun later(ms: Long, action: () -> Unit) {
        main.postAtTime({ if (!ended) action() }, this, SystemClock.uptimeMillis() + ms)
    }

    override fun offer(sdp: String) {
        if (ended) return
        async({ api.createSession(sdp, voice, directMode, speech) }) { result ->
            if (ended) return@async
            result.fold({
                subscription = it.subscription
                wire = LiveWire(subscription)
                peer.answer(it.sdp)
            }, { failed(it.display()) })
        }
    }

    override fun network(connected: Boolean) {
        if (ended) return
        disconnected = !connected
        if (connected) {
            peer.microphone(listening)
            if (!navigation) flush()
        } else {
            peer.microphone(false)
            val outage = ++lastDisconnect
            later(12000) {
                if (disconnected && lastDisconnect == outage) failed("Verbindung abgebrochen. Die Aufträge laufen in T3 weiter.")
            }
        }
        Talk.notifyUi()
    }

    override fun level(value: Float) {
        if (listening && !ended) {
            if (value > .43f) inputFrames++
            Talk.reportLevel(value)
        }
    }

    override fun playback(value: Float) {
        if (ended || !callReady || navigation || disconnected) return
        Talk.reportLevel(value, true)
        if (value > .097f) {
            val now = SystemClock.elapsedRealtime()
            val wasSpeaking = now < speakingUntil
            startedSpeaking = true
            speakingUntil = maxOf(speakingUntil, now + 450)
            if (!wasSpeaking) Talk.notifyUi()
        }
    }

    override fun event(payload: String) {
        if (ended) return
        when (val e = wire?.accept(payload)) {
            LiveEvent.Started -> if (!callReady) {
                callReady = true
                began = SystemClock.elapsedRealtime()
                if (muted) wire?.mute(true)?.let(peer::send)
                peer.microphone(listening)
                if (navigation) peer.playout(false)
                ready()
                speech.welcome()?.let { greeting ->
                    later(490) {
                        if (listening && !startedSpeaking && inputFrames < 2 && lastSpeech == 0L && busy == 0) {
                            wire?.greeting(greeting)?.let(peer::send)
                        }
                    }
                }
                Talk.notifyUi()
            }
            LiveEvent.Closed -> end(null)
            is LiveEvent.Failed -> {
                if (!callReady) failed("GPT-Live konnte nicht starten.")
                else {
                    hint = "Sprachkanal: " + e.code
                    Talk.notifyUi()
                }
            }
            is LiveEvent.Transcript -> {
                words.append(e.user, e.delta)
                val now = SystemClock.elapsedRealtime()
                if (e.user) {
                    lastSpeech = now
                    latestTurn = null
                    speakingUntil = 0
                    val version = ++signalCount
                    // The API protocol provides fragments instead of turn.done.
                    if (!subscription && hangUp(words.tail())) later(1150) {
                        if (version == signalCount && hangUp(words.tail())) end(null)
                    }
                } else {
                    startedSpeaking = true
                    if (navigation) interruptedSpeech = true
                    speakingUntil = now + 1050
                }
                if (now - lastSignal > 400) { lastSignal = now; Talk.notifyUi() }
            }
            is LiveEvent.UserTurn -> {
                if (finishedTurns.containsKey(e.id)) return
                lastSpeech = SystemClock.elapsedRealtime()
                latestTurn = e.id
                finishedTurns[e.id] = e.text
                if (finishedTurns.size > 12) finishedTurns.remove(finishedTurns.keys.first())
                if (hangUp(e.text)) { end(null); return }
                if (anonymousReceipt == signalCount) {
                    // A client handoff without a turn id already consumed these very fragments.
                    anonymousReceipt = -1
                    rememberDelegation(e.id)
                }
                val selection = questionTarget ?: Talk.current
                val conversation = session
                if (directMode) later(420) {
                    if (e.id !in delegatedTurns && e.text.any(Char::isLetterOrDigit)) {
                        rememberDelegation(e.id)
                        if (latestTurn == e.id) words.takeRequest()
                        questionTarget = null
                        submit(e.text, selection.copy(autoSettle = Talk.autoSettle), conversation, direct = true)
                    }
                }
            }
            is LiveEvent.Delegate -> {
                if (speech.reactions == "quiet") wire?.suppressAcknowledgement(e.id)?.let(peer::send)
                if (e.turnId != null && !rememberDelegation(e.turnId)) return
                val target = questionTarget ?: Talk.current
                val conversation = session
                val start = SystemClock.elapsedRealtime()
                queued++
                fun collect() {
                    val now = SystemClock.elapsedRealtime()
                    val turnId = e.turnId ?: latestTurn
                    val complete = turnId?.let { finishedTurns[it] }
                    // Wait for turn.done on ChatGPT. A premature delegation must not ship
                    // half of a long instruction while additional words are still arriving.
                    val waitingForTurn = subscription && now - start < 2000
                    val stillTalking = lastSpeech > 0 && now - lastSpeech < if (subscription) 1300 else 520
                    val firstWords = lastSpeech == 0L && now - start < 2200
                    if (complete == null && (waitingForTurn || stillTalking || firstWords)) {
                        later(110, ::collect)
                        return
                    }
                    queued--
                    if (e.turnId == null && turnId != null && !rememberDelegation(turnId)) return
                    val fragments = if (turnId == null || latestTurn == null || latestTurn == turnId) words.takeRequest() else null
                    val request = complete ?: fragments
                    if (request == null || request.none(Char::isLetterOrDigit)) {
                        if (queued == 0 && busy == 0) feedback(e.id, "Die Bitte kam nicht vollständig an. Bitte kurz nachfragen.", true)
                        return
                    }
                    if (hangUp(request)) { end(null); return }
                    if (subscription && turnId == null) anonymousReceipt = signalCount
                    questionTarget = null
                    submit(request, target.copy(autoSettle = Talk.autoSettle), conversation, e.id, directMode)
                }
                // The transcript can arrive shortly after its correlated handoff.
                later(390, ::collect)
            }
            null -> Unit
        }
    }

    private fun rememberDelegation(turn: String): Boolean {
        val first = delegatedTurns.add(turn)
        if (delegatedTurns.size > 80) delegatedTurns.remove(delegatedTurns.first())
        return first
    }

    private fun hangUp(text: String): Boolean {
        if (text.length > 95) return false
        val phrase = text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        return hangUpPattern.matches(phrase)
    }

    fun targetChanged() {
        questionTarget = null
        session = id()
    }

    fun submit(message: String, target: Selection = Talk.current, conversation: String = session,
               delegation: String? = null, direct: Boolean = true) {
        if (!direct && target.threadId == null && ConversationJobs.asksAboutCall(message)) {
            hint = jobs.summary
            feedback(delegation, jobs.spoken(), true)
            Talk.notifyUi()
            return
        }
        val key = id()
        dispatching++
        hint = "Übergabe an T3 …"
        Talk.notifyUi()
        val context = if (direct) "" else words.context()
        async({ api.dispatch(conversation, key, target, message, context, direct) }) { result ->
            if (ended) return@async
            dispatching--
            result.fold({
                hint = it.text.take(120)
                feedback(delegation, it.text, !it.watching)
                if (it.watching && it.id != null) {
                    val run = jobs.accepted(it, message, target)
                    val watch = Watch(run, delegation)
                    watches[run] = watch
                    later(700) { poll(watch) }
                    Talk.refreshJobs()
                }
            }, {
                hint = it.display()
                feedback(delegation, "T3 meldet: " + hint, true)
            })
            Talk.notifyUi()
        }
    }

    private class Watch(var key: ConversationJobs.Key, val delegation: String?) {
        var count = 0
        var lastUpdate = ""
        var failureCount = 0
    }

    private fun poll(w: Watch) {
        if (watches[w.key] !== w) return
        async({ api.detail(w.key.thread, w.key.run) }) { result ->
            if (ended || watches[w.key] !== w) return@async
            result.fold({ job ->
                val key = jobs.observed(w.key, job)
                if (key != w.key) {
                    watches.remove(w.key)
                    w.key = key
                    if (watches.containsKey(key)) return@async
                    watches[key] = w
                }
                w.count++
                w.failureCount = 0
                if (!job.live || job.waiting) {
                    watches.remove(w.key)
                    if (job.waiting && Talk.target == null) questionTarget = Selection(job.projectId, null, job.id)
                    val answer = job.text.ifBlank { job.state }
                    hint = if (job.waiting) "Rückfrage · " + job.project else job.state + " · " + job.project
                    feedback(w.delegation, job.project + " · " + job.model + ". " + answer, true)
                    Talk.refreshJobs()
                } else {
                    val line = job.activity.lastOrNull()?.text
                    if (!line.isNullOrBlank() && line != w.lastUpdate) {
                        w.lastUpdate = line
                        hint = job.model + " · " + line.take(90)
                        if (w.count % 3 == 1) feedback(w.delegation, "Zwischenstand, Auftrag läuft: $line", false)
                    }
                    later(if (w.count < 15) 1850 else 4200) { poll(w) }
                }
            }, {
                if (it is Problem && it.code in setOf("unpaired", "t3_not_found", "run_missing", "t3_forbidden")) {
                    watches.remove(w.key)
                    jobs.unavailable(w.key)
                    hint = it.display()
                    feedback(w.delegation, hint, true)
                    Talk.notifyUi()
                    return@async
                }
                w.failureCount++
                hint = it.display()
                if (w.failureCount == 3) jobs.unavailable(w.key)
                if (w.failureCount == 3) feedback(w.delegation, "Der Status ist vorübergehend nicht erreichbar.", true)
                later((2400L * w.failureCount).coerceAtMost(18000)) { poll(w) }
            })
            Talk.notifyUi()
        }
    }

    private fun feedback(delegation: String?, text: String, speak: Boolean) {
        if (ended || !callReady) return
        if (disconnected || navigation) {
            if (speak) pendingSpeech.addLast(delegation to text)
            return
        }
        wire?.feedback(delegation, text, speak)?.forEach(peer::send)
    }
    private fun flush() {
        while (!disconnected && !navigation && pendingSpeech.isNotEmpty()) {
            val (delegate, answer) = pendingSpeech.removeFirst()
            feedback(delegate, answer, true)
        }
    }

    /** Temporary audio focus loss is not a hang-up and must never undo a manual mute. */
    fun navigation(paused: Boolean) {
        if (ended || paused == navigation) return
        navigation = paused
        if (paused) {
            interruptedSpeech = SystemClock.elapsedRealtime() < speakingUntil
            peer.microphone(false)
            peer.playout(false)
        } else {
            peer.playout(true)
            peer.microphone(listening)
            if (interruptedSpeech && pendingSpeech.isEmpty() && !muted && callReady) {
                feedback(null, "Navigation interrupted the last sentence. Briefly repeat the point that was missed in the selected language. Do not start a new task.", true)
            }
            interruptedSpeech = false
            flush()
        }
        Talk.notifyUi()
    }

    fun toggleMute() {
        if (ended) return
        muted = !muted
        if (muted) peer.microphone(false)
        if (callReady) wire?.mute(muted)?.let(peer::send)
        if (!muted) peer.microphone(listening)
        Talk.notifyUi()
    }

    override fun failed(message: String) { if (!ended) end(message) }

    fun close() {
        if (ended) return
        ended = true
        main.removeCallbacksAndMessages(this)
        watches.clear()
        finishedTurns.clear()
        delegatedTurns.clear()
        pendingSpeech.clear()
        peer.shutdown(if (callReady) wire?.close() else null)
    }

    private companion object {
        val hangUpPattern = Regex("(?:(?:t3 talk|bitte|okay|ok|danke(?:schön| schoen| schön)?|vielen dank|alles klar|super|perfekt|gut|so|ja|jetzt|dann|also|und|das war s|das wars|bis dann) )*" +
            "(?:(?:leg(?:e)? (?:jetzt |bitte )*auf|auflegen|(?:beende|stoppe) (?:bitte )?(?:das |unser |dieses )?" +
            "(?:gespräch|gespraech|telefonat|den anruf)|(?:gespräch|gespraech|anruf) beenden|hang up|end (?:this |the )?call)" +
            "|tschü+s+(?:i|chen)?|tschue+s+|tsch[au]+|ciao|auf wiedersehen|auf wiederhören|mach s gut|machs gut|bis dann|bis später|goodbye|bye(?: bye)?)" +
            "(?: (?:jetzt|bitte|danke|tschüss|tschüssi|ciao|bis dann|bis später|t3 talk|für heute|mach s gut|machs gut))*")
    }
}
