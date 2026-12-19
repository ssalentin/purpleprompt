package dev.t3talk

import android.os.SystemClock
import android.os.CancellationSignal
import dev.t3talk.costs.CallMeter
import dev.t3talk.costs.CostRecord
import dev.t3talk.costs.CostTracker
import dev.t3talk.live.ActivatablePeer
import dev.t3talk.live.LiveEvent
import dev.t3talk.live.LiveWire
import dev.t3talk.live.PreparedCall
import dev.t3talk.live.TranscriptWindow
import java.util.ArrayDeque

/** Session state, WebRTC callbacks and UI transitions are serialized on the Android main looper. */
internal class LiveCall(
    private val api: TalkApi, private val voice: String,
    private val peerFactory: (VoiceListener) -> VoicePeer,
    private val ready: () -> Unit, private val end: (String?) -> Unit,
    directMode: Boolean? = null,
    private val speech: Speech = Talk.speech,
    phoneFactory: ((PhoneEvents) -> PhoneEngine)? = null,
    private val preparedCall: PreparedCall<out ActivatablePeer>? = null,
    private val keyFingerprint: String = "",
    private val costTracker: CostTracker? = null,
    private val titleRefiner: ((message: String, context: String) -> String?)? = { msg, ctx ->
        Talk.summarizeTaskTitle(msg, ctx)
    },
) : VoiceListener {
    val initialFallback = Talk.autoDestination
    private val modeOverride = directMode
    val directMode get() = modeOverride ?: Talk.projectConversation
    private var initialDirect = false
    // Only the chosen speech path may claim the microphone. The Android mode uses
    // the same T3 routing and job state but has no SDP, RTC peer or OpenAI account.
    private val rtc: VoicePeer? = when {
        phoneFactory != null -> null
        preparedCall != null -> preparedCall.peer as? VoicePeer ?: peerFactory(this)
        else -> peerFactory(this)
    }
    private val peer get() = checkNotNull(rtc)
    val usedInstantConnect: Boolean = preparedCall != null && phoneFactory == null
    private var lastActivityMs = 0L
    private var videoSinceMs = 0L
    private var cameraReminded = false
    private var warnedBudget80 = false
    private var warnedBudget100 = false
    private var meterRecordedFinal = false
    private val meter: CallMeter? = if (phoneFactory == null && Talk.catalog?.mode == "api") {
        CallMeter(
            id = id(),
            startedAtMs = System.currentTimeMillis(),
            model = speech.model ?: LIVE_12,
            keyFingerprint = keyFingerprint,
            instantConnect = usedInstantConnect,
        )
    } else null
    fun meterSnapshot(): CostRecord? = meter?.snapshot()
    val inStandby: Boolean get() = meter?.inStandby == true
    private var phoneListening = false
    private var phoneSpeaking = false
    private var phoneSpeechId = 0
    private val phone = phoneFactory?.invoke(object : PhoneEvents {
        override fun ready() = phoneReady()
        override fun input(text: String) = phoneInput(text)
        override fun listening(active: Boolean) {
            if (ended) return
            phoneListening = active
            if (active) signalListening()
            Talk.notifyUi()
        }
        override fun speaking(active: Boolean) = phoneSpeaking(active)
        override fun level(value: Float) = this@LiveCall.level(value)
        override fun failure(message: String) = failed(message)
    })
    private val join = CancellationSignal()
    private val expectedMode = Talk.catalog?.mode
    private val requestedModel = speech.model ?: Talk.catalog?.liveModels?.firstOrNull()
    var sessionSettings: LiveEvent.Started? = null
        private set
    val liveModel get() = sessionSettings?.model ?: requestedModel
    private var session = id()
    private var wire: LiveWire? = null
    private val words = TranscriptWindow()
    val jobs = ConversationJobs()
    private val watches = mutableMapOf<ConversationJobs.Key, Watch>()
    private val regeneratedRuns = mutableSetOf<String>()
    private var startedSpeaking = false
    private var inputFrames = 0
    private var interruptedSpeech = false
    var navigation = false
        private set
    private val finishedTurns = linkedMapOf<String, String>()
    private val delegatedTurns = linkedSetOf<String>()
    private val cameraTurns = linkedSetOf<String>()
    private var utterance = ""
    private var visualTurn = false
    private var localVisualContext = false
    // Helps a question that arrives before the first result. Scene updates themselves
    // are independent of language and never require a spoken command.
    private val visualQuestion = Regex(
        """(?i)\b(siehst|sehen|erkennst|erkennen|lies|lesen|steht (da|hier|auf)|was (ist|sind) (das|hier|da)|was (halte|zeige) ich|welche (farbe|zahl|ziffern?)|wie viele|im bild|vor der kamera|can you (see|read)|what('s| is| are| am i (holding|showing)| do you see)|how many|what colou?r|in (the )?(picture|image|frame))\b"""
    )
    private val taskOrActionIntent = Regex(
        """(?i)\b(webseite|website|homepage|seite|url|link|internet|web|online|google|googeln|browser|aufrufen|öffnen|oeffnen|nachschauen|nachsehen|recherchier\w*|such\w*|find\w*|preis|kosten|kauf\w*|bestell\w*|auftrag|aufgabe|task|notier\w*|merk\w*|speicher\w*|erstell\w*|anlegen|schreib\w*|send\w*|schick\w*|projekt|repo|thread|kalender|termin|mail|email|t\s*(?:3|drei|three)|open|browse|search|look\s+up|research|create|save|add|check\s+online|find\s+online|buy|order)\b"""
    )
    private fun isPureVisualQuestion(text: String): Boolean =
        visualQuestion.containsMatchIn(text) && !taskOrActionIntent.containsMatchIn(text)
    private var cameraEpoch = -1L
    private var localReceipt = -1
    private var latestTurn: String? = null
    private var anonymousReceipt = -1
    private var subscription = false
    private var awaitingProject = false
    private var projectLookup: Any? = null
    var pendingProjectView = false
    private var questionTarget: Selection? = null
    private var lastDisconnect = 0L
    private var signalCount = 0
    private var ended = false
    private var farewell: Farewell? = null
    private var lastOutputText = -1L
    private var lastOutputAudio = -1L
    val finishing get() = farewell != null
    private var disconnected = false
    private var pendingSpeech = ArrayDeque<Pair<String?, String>>()
    private var dispatching = 0
    private var lastSpeech = 0L
    private var speakingUntil = 0L
    private var lastSignal = 0L
    private var queued = 0
    private var callReady = false
    private var started = false
    private var offered = false
    private var localCapture = false
    private var signalled = false
    val buffered get() = !callReady && localCapture
    private val pendingTurns = linkedMapOf<String, () -> Unit>()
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
    val boosted get() = rtc != null && Talk.boost.gain(route) > 1.0
    fun applySpeakerBoost() {
        if (!ended) rtc?.gain(Talk.boost.gain(route))
    }
    var hint = ""
        private set
    val busy get() = dispatching + watches.size
    val sending get() = dispatching > 0
    private val canRecord get() = !muted && !navigation && !disconnected && !finishing && !ended
    val camera = LiveCamera(rtc?.video, expectedMode, expectedMode == "chatgpt" && Talk.catalog?.frameCheck == true,
        api, { callReady && canRecord }, { words.takeRequest() }, { text ->
            if (!ended && !finishing && !disconnected) wire?.guidance(text)?.forEach(peer::send)
        }, { text -> feedback(null, text, true) }, { sending ->
            meter?.onVideo(sending)
            if (sending) {
                videoSinceMs = SystemClock.elapsedRealtime()
                cameraReminded = false
                lastActivityMs = videoSinceMs
            } else {
                videoSinceMs = 0L
                cameraReminded = false
            }
            Talk.notifyUi()
        }, onCameraOpened = { words.markDispatched() })

    override fun videoReady() { if (!ended) Talk.notifyUi() }

    val listening get() = canRecord && (if (phone == null) callReady || localCapture else phoneListening && !phoneSpeaking)
    val status get() = when {
        disconnected -> "Verbinde erneut"
        navigation -> "Ansage läuft"
        finishing -> "Bis bald"
        muted -> "Stummgeschaltet"
        phoneSpeaking -> "Ich antworte"
        phone != null && callReady && !listening -> "Mikrofon startet"
        !listening -> "Verbinde …"
        SystemClock.elapsedRealtime() < speakingUntil -> "Ich antworte"
        else -> "Ich höre zu"
    }

    fun start() {
        if (ended || started) return
        started = true
        if (phone != null) {
            later(20000) { if (!callReady) failed("Die Android-Sprachdienste antworten nicht.") }
            phone.start()
            return
        }
        later(34000) { if (!callReady) failed("GPT-Live antwortet nicht. Bitte das Netz prüfen.") }
        val instant = preparedCall
        if (instant != null && rtc === instant.peer) {
            VoiceTiming.mark("offer")
            VoiceTiming.mark("answer")
            initialDirect = directMode
            subscription = false
            wire = LiveWire(false)
            peer.video?.requested = instant.config.video
            instant.peer.activate(this, instant.ticket.sdp)
            syncMic()
        } else {
            peer.video?.requested = Talk.catalog?.liveVideo == true && requestedModel == LIVE_12
            peer.connect()
            syncMic()
        }
    }

    private fun phoneReady() {
        if (ended || callReady) return
        callReady = true
        VoiceTiming.mark("ready")
        began = SystemClock.elapsedRealtime()
        val hello = speech.phoneGreeting()
        if (!muted && !navigation && hello.isNotBlank()) phone?.speak(hello)
        syncMic()
        Talk.notifyUi()
    }

    private fun phoneInput(text: String) {
        if (!canRecord || !callReady || text.isBlank()) return
        VoiceTiming.mark("userEnd")
        if (hangUp(text)) return sayGoodbye(text)
        if (CameraCommand.parse(text) != null) {
            phone?.speak("Die Kamera benötigt ein Gespräch mit GPT-Live 1.2.")
            return
        }
        val selection = questionTarget ?: Talk.current
        questionTarget = null
        submit(text, selection.copy(autoSettle = Talk.autoSettle), direct = true)
    }

    private fun phoneSpeaking(active: Boolean) {
        if (ended) return
        phoneSpeaking = active
        val current = ++phoneSpeechId
        if (!active && finishing && !navigation) later(650) {
            if (finishing && !navigation && !phoneSpeaking && current == phoneSpeechId) end(null)
        }
        Talk.notifyUi()
    }

    private fun later(ms: Long, action: () -> Unit) {
        main.postAtTime({ if (!ended) action() }, this, SystemClock.uptimeMillis() + ms)
    }

    override fun offer(sdp: String) {
        if (ended || offered) return
        offered = true
        VoiceTiming.mark("offer")
        initialDirect = directMode
        async({ api.connect(sdp, voice, initialDirect, speech, join, expectedMode) }) { result ->
            if (ended) return@async
            result.fold({
                VoiceTiming.mark("answer")
                subscription = it.subscription
                wire = LiveWire(subscription)
                peer.answer(it.sdp)
            }, { failed(it.display()) })
        }
    }

    private fun syncMic() {
        if (phone != null) {
            phone.listen(callReady && canRecord)
            return
        }
        when {
            !canRecord -> {
                camera.stop()
                localCapture = false
                peer.microphone(false)
            }
            callReady -> peer.microphone(true)
            started -> peer.primeMicrophone()
        }
    }

    override fun capturing() {
        if (!canRecord || !started || callReady || localCapture) return
        localCapture = true
        signalListening()
        Talk.notifyUi()
    }

    private fun signalListening() {
        if (!signalled && listening) {
            signalled = true
            ready()
        }
    }

    override fun network(connected: Boolean) {
        if (ended) return
        val recovering = disconnected && connected
        disconnected = !connected
        syncMic()
        if (connected) {
            if (recovering && camera.used) camera.confirmOff()
            VoiceTiming.mark("dtls")
            if (!navigation) flush()
        } else {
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
        if (value > .035f) {
            lastOutputAudio = SystemClock.elapsedRealtime()
            farewell?.audio(lastOutputAudio)
        }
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
            is LiveEvent.Started -> if (!callReady) {
                VoiceTiming.mark("ready")
                sessionSettings = e
                if (e.model != null && !supportsVideo(e.model)) peer.video?.requested = false
                callReady = true
                began = SystemClock.elapsedRealtime()
                lastActivityMs = began
                meter?.markConnected()
                if (meter != null && costTracker != null) startCostGuard()
                if (muted) wire?.mute(true)?.let(peer::send)
                syncMic()
                if (navigation) peer.playout(false)
                signalListening()
                if (directMode != initialDirect) modeChanged()
                speech.welcome()?.let { greeting ->
                    later(90) {
                        if (listening && !startedSpeaking && inputFrames < 2 && lastSpeech == 0L && busy == 0) {
                            wire?.greeting(greeting)?.let(peer::send)
                        }
                    }
                }
                Talk.notifyUi()
            }
            is LiveEvent.Usage -> {
                meter?.onUsage(e.seconds, e.activeSeconds, e.pausedSeconds, isFinal = false)
                Talk.notifyUi()
            }
            is LiveEvent.Standby -> {
                meter?.onStandby(e.paused)
                Talk.notifyUi()
            }
            is LiveEvent.Closed -> {
                meter?.onUsage(e.usageSeconds, e.activeSeconds, e.pausedSeconds, isFinal = true)
                meterRecordedFinal = true
                end(null)
            }
            is LiveEvent.Failed -> {
                if (!callReady) failed("GPT-Live konnte nicht starten.")
                else {
                    hint = "Sprachkanal: " + e.code
                    Talk.notifyUi()
                }
            }
            is LiveEvent.Transcript -> {
                val now = SystemClock.elapsedRealtime()
                lastActivityMs = now
                if (!e.user && !navigation) {
                    lastOutputText = now
                    farewell?.words(now)
                }
                if (finishing) return
                if (e.user && (lastSpeech == 0L || latestTurn != null ||
                        !subscription && (now - lastSpeech >= COMMAND_PAUSE || lastOutputText > lastSpeech))) {
                    if (visualTurn) words.takeRequest()
                    utterance = ""
                    visualTurn = false
                    cameraEpoch = camera.epoch
                }
                words.append(e.user, e.delta)
                if (camera.active || visualTurn) localVisualContext = true
                if (e.user) {
                    visualTurn = visualTurn || camera.active
                    if (utterance.length <= 200) utterance += e.delta.take(201)
                    lastSpeech = now
                    latestTurn = null
                    speakingUntil = 0
                    val version = ++signalCount
                    // On the API protocol, wait for a complete interruption-free utterance.
                    // Never start from a partial "Kamera an ... ist kein Befehl".
                    if (!subscription) CameraCommand.parse(utterance)?.let { command ->
                        later(COMMAND_PAUSE) {
                            if (version == signalCount && !finishing) {
                                localReceipt = version
                                words.takeRequest()
                                if (command == CameraCommand.OFF || cameraEpoch == camera.epoch && canRecord)
                                    camera.command(command)
                            }
                        }
                    }
                    // Free conversation may never delegate a navigation command. Consume
                    // the completed API fragments once, even if a handoff arrives later.
                    if (!subscription && (awaitingProject || ProjectSwitch.requested(utterance, Talk.catalog) != null ||
                            Talk.target == null && ProjectSwitch.asksForProjectList(utterance))) {
                        val conversation = session
                        later(COMMAND_PAUSE) {
                            if (version == signalCount && localReceipt != version && !finishing && !hangUp(utterance) &&
                                words.takeRequest() != null) {
                                localReceipt = version
                                submit(utterance, conversation = conversation)
                            }
                        }
                    }
                    val goodbye = utterance.takeIf(::hangUp) ?: words.tail().takeIf(::hangUp)
                    if (!subscription && goodbye != null) later(COMMAND_PAUSE) {
                        val current = utterance.takeIf(::hangUp) ?: words.tail().takeIf(::hangUp)
                        if (version == signalCount && !finishing && current != null) {
                            words.takeRequest()
                            sayGoodbye(current)
                        }
                    }
                } else {
                    startedSpeaking = true
                    if (navigation) interruptedSpeech = true
                    speakingUntil = now + 1050
                }
                if (now - lastSignal > 400) { lastSignal = now; Talk.notifyUi() }
            }
            is LiveEvent.UserTurn -> {
                if (finishing || finishedTurns.containsKey(e.id) || e.id in cameraTurns) return
                VoiceTiming.mark("userEnd")
                if (hangUp(e.text)) { sayGoodbye(e.text); return }
                lastSpeech = SystemClock.elapsedRealtime()
                latestTurn = e.id
                finishedTurns[e.id] = e.text
                if (finishedTurns.size > 12) finishedTurns.remove(finishedTurns.keys.first())
                val command = CameraCommand.parse(e.text)
                val switching = awaitingProject || ProjectSwitch.requested(e.text, Talk.catalog) != null
                val local = command != null || (!switching && (camera.active || visualTurn) && !addressesT3.containsMatchIn(e.text))
                if (local) {
                    rememberDelegation(e.id)
                    cameraTurns.add(e.id)
                    if (cameraTurns.size > 80) cameraTurns.remove(cameraTurns.first())
                    words.takeRequest()
                }
                if (anonymousReceipt == signalCount) {
                    // A client handoff without a turn id already consumed these very fragments.
                    anonymousReceipt = -1
                    rememberDelegation(e.id)
                }
                pendingTurns.remove(e.id)?.invoke()
                pendingTurns.remove("")?.invoke()
                val eligible = utterance.isEmpty() || cameraEpoch == camera.epoch
                utterance = ""
                visualTurn = false
                if (local) {
                    if (command != null && (command == CameraCommand.OFF || eligible && canRecord))
                        camera.command(command)
                    else if (command == null && eligible && canRecord && camera.active && visualQuestion.containsMatchIn(e.text))
                        camera.question()
                    return
                }
                val selection = questionTarget ?: Talk.current
                val conversation = session
                if (e.id !in delegatedTurns && (directMode || switching)) later(65) {
                    if (!finishing && e.id !in delegatedTurns && e.text.any(Char::isLetterOrDigit)) {
                        rememberDelegation(e.id)
                        if (latestTurn == e.id) words.takeRequest()
                        questionTarget = null
                        submit(e.text, selection.copy(autoSettle = Talk.autoSettle), conversation, direct = true)
                    }
                }
            }
            is LiveEvent.Delegate -> {
                if (finishing) return
                VoiceTiming.mark("delegate")
                if (speech.reactions == "quiet") wire?.suppressAcknowledgement(e.id)?.let(peer::send)
                if (e.turnId != null && !rememberDelegation(e.turnId)) return
                val target = questionTarget ?: Talk.current
                val conversation = session
                val direct = directMode
                val start = SystemClock.elapsedRealtime()
                queued++
                var consumed = false
                val key = e.turnId.orEmpty()
                fun collect() {
                    if (finishing || consumed) return
                    val now = SystemClock.elapsedRealtime()
                    val turnId = e.turnId ?: latestTurn
                    val complete = turnId?.let { finishedTurns[it] }
                    // Wait for turn.done on ChatGPT. A premature delegation must not ship
                    // half of a long instruction while additional words are still arriving.
                    val waitingForTurn = subscription && now - start < 2000
                    val pause = when {
                        subscription -> 1300L
                        awaitingProject || ProjectSwitch.requested(utterance, Talk.catalog) != null ||
                            ProjectSwitch.asksForProjectList(utterance) -> COMMAND_PAUSE
                        else -> 520L
                    }
                    val stillTalking = lastSpeech > 0 && now - lastSpeech < pause
                    val firstWords = lastSpeech == 0L && now - start < 2200
                    val waitForVisualName = !subscription && (camera.active || visualTurn) &&
                        now - start < 1100L &&
                        (!words.hasAssistantSinceDispatch() || (lastOutputText > 0 && now - lastOutputText < 250L))
                    if ((complete == null && (waitingForTurn || stillTalking || firstWords)) || waitForVisualName) {
                        later(110, ::collect)
                        return
                    }
                    consumed = true
                    pendingTurns.remove(key)
                    queued--
                    if (turnId in cameraTurns || !subscription && localReceipt == signalCount) return
                    if (e.turnId == null && turnId != null && !rememberDelegation(turnId)) return
                    val fragments = if (turnId == null || latestTurn == null || latestTurn == turnId) words.takeRequest() else null
                    val request = complete ?: fragments
                    if (request == null || request.none(Char::isLetterOrDigit)) {
                        if (queued == 0 && busy == 0) feedback(e.id, "Die Bitte kam nicht vollständig an. Bitte kurz nachfragen.", true)
                        return
                    }
                    val effectiveRequest = if (!subscription &&
                        ProjectSwitch.requested(request, Talk.catalog) == null &&
                        !ProjectSwitch.asksForProjectList(request) &&
                        utterance.isNotBlank() &&
                        (ProjectSwitch.requested(utterance, Talk.catalog) != null ||
                            ProjectSwitch.asksForProjectList(utterance))
                    ) utterance else request
                    // Missing finals cannot authorize a camera start. In subscription mode, any
                    // visual turn stays out of project dispatch unless addressed to T3; in API
                    // mode, actionable/task requests about what is on camera flow to T3 with context.
                    val cameraRestricted = (camera.active || visualTurn) &&
                        !addressesT3.containsMatchIn(effectiveRequest) &&
                        !awaitingProject && ProjectSwitch.requested(effectiveRequest, Talk.catalog) == null &&
                        !ProjectSwitch.asksForProjectList(effectiveRequest)
                    if (CameraCommand.parse(effectiveRequest) != null ||
                        !subscription && CameraCommand.parse(utterance) != null ||
                        cameraRestricted && (subscription || isPureVisualQuestion(effectiveRequest))) return
                    if (hangUp(effectiveRequest)) { sayGoodbye(effectiveRequest); return }
                    if (subscription && turnId == null) anonymousReceipt = signalCount
                    questionTarget = null
                    submit(effectiveRequest, target.copy(autoSettle = Talk.autoSettle), conversation, e.id, direct)
                }
                // ChatGPT supplies a final, correlated transcript. Wake on that exact event.
                // Keep the quiet-window fallback for a missing final event or API fragments.
                if (subscription) {
                    pendingTurns[key] = ::collect
                    collect()
                } else later(390, ::collect)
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
        val phrase = text.lowercase(java.util.Locale.ROOT)
            .replace("ß", "ss")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
        return hangUpPattern.matches(phrase)
    }

    private fun sayGoodbye(text: String) {
        if (ended || finishing) return
        val phrase = text.lowercase(java.util.Locale.ROOT)
            .replace("ß", "ss")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
        if (immediateEnd.containsMatchIn(phrase)) { end(null); return }
        val now = SystemClock.elapsedRealtime()
        // The assistant may have started replying before turn.done reached the data channel.
        val responding = lastSpeech > 0L && lastOutputAudio >= lastSpeech && now - lastOutputAudio < 900L
        val drain = Farewell(now, responding)
        if (lastSpeech > 0L && lastOutputText >= lastSpeech && now - lastOutputText < 2000L)
            drain.words(lastOutputText)
        farewell = drain
        syncMic()
        pendingSpeech.clear()
        watches.values.forEach { it.cancel.cancel() }
        watches.clear()
        hint = ""
        Talk.notifyUi()
        if (phone != null) {
            phone.speak(speech.phoneGreeting(farewell = true))
            fun checkFarewell() {
                if (navigation || phoneSpeaking) later(1000, ::checkFarewell)
                else end(null)
            }
            later(8500, ::checkFarewell)
            return
        }
        fun checkOutput() {
            when (drain.tick(SystemClock.elapsedRealtime(), navigation || disconnected)) {
                Farewell.Action.FINISH -> { end(null); return }
                Farewell.Action.PROMPT -> wire?.greeting(
                    "The caller said goodbye. If you haven't already replied, say one short, warm goodbye in the conversation language now. No question and no task."
                )?.let(peer::send)
                Farewell.Action.WAIT -> Unit
            }
            later(80, ::checkOutput)
        }
        checkOutput()
    }

    private fun modeChanged() {
        if (phone != null || !callReady || ended || finishing || modeOverride != null) return
        val info = if (directMode)
            "Projektwechsel. Übergib jede inhaltliche Frage und jeden Auftrag an T3. Für Antworten gilt nur der neue Projektverlauf. Warte auf die Ergebnisse."
        else "No Project. Wir sprechen frei über allgemeine Themen. Delegiere nur konkrete Aufträge, T3-Status und Fragen zu aktuellen oder persönlichen Daten."
        wire?.guidance(info)?.forEach(peer::send)
    }

    fun targetChanged() {
        awaitingProject = false
        projectLookup = null
        pendingProjectView = false
        questionTarget = null
        session = id()
        modeChanged()
    }

    private fun availableProjects(catalog: Catalog, subset: List<Project> = catalog.projects): String =
        subset.sortedWith(compareBy<Project> { it.free }.thenBy { it.title.lowercase(java.util.Locale.ROOT) })
            .joinToString(", ") { displayProject(it.title) }
            .take(700)

    private fun respondWithProjectList(delegation: String?, switching: Boolean) {
        val ticket = Any()
        projectLookup = ticket
        fun answer() {
            val catalog = Talk.catalog ?: run {
                hint = "Keine Projektliste verfügbar."
                feedback(delegation, "Keine Projektliste verfügbar.", true)
                Talk.notifyUi()
                return
            }
            val names = availableProjects(catalog)
            val count = catalog.projects.size
            hint = if (count == 1) "1 Projekt verfügbar" else "$count Projekte verfügbar"
            val head = if (count == 1) "In T3 ist 1 Projekt verfügbar: $names."
                else "In T3 sind $count Projekte verfügbar: $names."
            val spoken = if (switching) "$head Zu welchem Projekt möchtest du wechseln?" else head
            feedback(delegation, spoken, true)
            Talk.notifyUi()
        }
        Talk.refreshProjects { _ ->
            if (ended || finishing || Talk.call !== this || projectLookup !== ticket) return@refreshProjects
            projectLookup = null
            answer()
        }
    }

    private fun switchProject(name: String, delegation: String?) {
        awaitingProject = true
        projectLookup = null
        fun reply(text: String, spoken: String = text) {
            hint = text
            feedback(delegation, spoken, true)
            Talk.notifyUi()
        }
        fun resolve(refresh: Boolean) {
            val catalog = Talk.catalog ?: return reply("Keine Projektliste verfügbar.")
            val matches = ProjectSwitch.matches(name, catalog)
            val project = matches.singleOrNull()
            when {
                name.isBlank() -> reply(
                    "Zu welchem Projekt möchtest du wechseln?",
                    "Zu welchem Projekt möchtest du wechseln? Verfügbare Projekte: ${availableProjects(catalog)}.",
                )
                project != null -> {
                    Talk.chooseProject(project.id)
                    pendingProjectView = true
                    reply("Gewechselt zu ${catalog.project(project.id)}.")
                }
                matches.isNotEmpty() -> reply(
                    "Mehrere Projekte passen. Bitte wähle das Projekt in der App.",
                    "Mehrere Projekte passen: ${availableProjects(catalog, matches)}. Welches meinst du?",
                )
                refresh -> {
                    val ticket = Any()
                    projectLookup = ticket
                    Talk.refreshProjects { ok ->
                        if (ended || finishing || Talk.call !== this || projectLookup !== ticket) return@refreshProjects
                        projectLookup = null
                        if (ok) resolve(false) else {
                            val latest = Talk.catalog ?: catalog
                            val known = availableProjects(latest)
                            reply(
                                "Projektliste nicht erreichbar. Bitte nenne das Projekt erneut.",
                                if (known.isNotEmpty())
                                    "Projektliste gerade nicht erreichbar. Bekannte Projekte: $known. Welches meinst du?"
                                else "Projektliste nicht erreichbar. Bitte nenne das Projekt erneut.",
                            )
                        }
                    }
                }
                else -> reply(
                    "Projekt nicht gefunden. Wie heißt es in der App?",
                    "Projekt nicht gefunden. Verfügbare Projekte: ${availableProjects(catalog)}. Welches meinst du?",
                )
            }
        }
        resolve(true)
    }

    fun submit(message: String, target: Selection = Talk.current, conversation: String = session,
               delegation: String? = null, direct: Boolean = true) {
        if (ended || finishing) return
        // A delayed handoff must never dispatch into the conversation we just left.
        if (conversation != session) return
        val name = ProjectSwitch.requested(message, Talk.catalog)
        if (name != null || awaitingProject) {
            if (name == null && ProjectSwitch.cancelsSwitch(message)) {
                awaitingProject = false
                projectLookup = null
                hint = "Projektwechsel abgebrochen."
                feedback(delegation, "Projektwechsel abgebrochen.", true)
                Talk.notifyUi()
            } else if (name == null && ProjectSwitch.asksForProjectList(message)) {
                respondWithProjectList(delegation, switching = true)
            } else if (name == null && projectLookup != null) {
                feedback(delegation, "Ich suche das Projekt noch. Bitte warte auf die Bestätigung.", true)
            } else switchProject(name ?: message, delegation)
            return
        }
        if (target.threadId == null && ProjectSwitch.asksForProjectList(message)) {
            respondWithProjectList(delegation, switching = false)
            return
        }
        if (target.threadId == null && target.threadMode != "side" &&
            (!direct || target.threadMode == "project") && ConversationJobs.asksAboutCall(message)) {
            hint = jobs.summary
            feedback(delegation, jobs.spoken(), true)
            Talk.notifyUi()
            return
        }
        val key = id()
        VoiceTiming.mark("dispatch")
        dispatching++
        hint = "Übergabe an T3 …"
        val context = when {
            localVisualContext -> words.localContext(excludeTrailingUserText = message)
            !direct && target.threadMode == null -> words.context()
            else -> ""
        }
        val titleContext = context.ifBlank { if (message.trim().length <= 48) words.context() else "" }
        localVisualContext = false
        words.markDispatched()
        if (target.threadMode == "side" && session == conversation) {
            Talk.sideNext = false
            if (Talk.free) modeChanged()
        }
        Talk.notifyUi()
        async({ api.dispatch(conversation, key, target, message, context, direct) }) { result ->
            if (ended || finishing) return@async
            VoiceTiming.mark("accepted")
            dispatching--
            result.fold({
                if (it.main && it.projectId != null && it.id != null) Talk.rememberMain(it.projectId, it.id)
                hint = if (it.watching) "" else it.text
                feedback(delegation, it.text, !it.watching)
                if (it.watching && it.id != null) {
                    val run = jobs.accepted(it, it.title ?: "Sprachauftrag", target, message)
                    val watch = Watch(run, delegation, conversation)
                    watches[run] = watch
                    poll(watch)
                    Talk.refreshJobs()
                    val refiner = titleRefiner
                    if (refiner != null && it.subject != "Zugangsdaten") {
                        async({ refiner(message, titleContext) }) { titleResult ->
                            val refined = titleResult.getOrNull()?.takeIf { s -> s.isNotBlank() } ?: return@async
                            if (Talk.call === this@LiveCall || Talk.previous === jobs) {
                                if (jobs.refineSubject(it.id, watch.key.run ?: it.runId, refined)) {
                                    Talk.notifyUi()
                                }
                            }
                        }
                    }
                }
            }, {
                hint = it.display()
                feedback(delegation, "T3 meldet: " + hint, true)
            })
            Talk.notifyUi()
        }
    }

    private class Watch(var key: ConversationJobs.Key, val delegation: String?, val conversation: String) {
        var count = 0
        var revision: String? = null
        var lastUpdate = ""
        var failureCount = 0
        val cancel = CancellationSignal()
    }

    private fun poll(w: Watch) {
        if (watches[w.key] !== w) return
        val start = SystemClock.elapsedRealtime()
        val waitMs = when {
            w.count == 0 -> 0 // The first step belongs on screen before the job finishes.
            w.count < 18 -> 1200
            else -> 2600
        }
        observe({ api.watch(w.key.thread, w.key.run, waitMs, w.cancel, w.revision) }) { result ->
            if (ended || watches[w.key] !== w) return@observe
            result.fold({ job ->
                val key = jobs.observed(w.key, job)
                if (key != w.key) {
                    watches.remove(w.key)
                    w.key = key
                    if (watches.containsKey(key)) return@observe
                    watches[key] = w
                }
                w.revision = job.revision
                w.count++
                w.failureCount = 0
                if (!job.live || job.waiting) {
                    watches.remove(w.key)
                    if (job.waiting && Talk.target == null && w.conversation == session)
                        questionTarget = Selection(job.projectId, null, job.id)
                    VoiceTiming.mark("result")
                    val answer = job.text.ifBlank { job.state }
                    hint = if (job.waiting) "Rückfrage · " + job.project else job.state + " · " + job.project
                    feedback(w.delegation, if (phone != null) answer else job.project + " · " + job.model + ". " + answer, true)
                    Talk.refreshJobs()
                    if (job.status == "completed" && !job.waiting && jobs.subjectOf(job) != "Zugangsdaten") {
                        val runKey = "${job.id}:${job.runId.orEmpty()}"
                        if (regeneratedRuns.add(runKey)) {
                            async({ api.regenerateTitle(job.id) }) { regenResult ->
                                if (regenResult.getOrNull() == true) {
                                    jobs.markTitleRegenerated(job.id)
                                    main.postDelayed({ if (Talk.paired) Talk.refreshJobs() }, 3500L)
                                }
                            }
                        }
                    }
                } else {
                    val line = job.activity.lastOrNull()?.text
                    if (!line.isNullOrBlank() && line != w.lastUpdate) {
                        w.lastUpdate = line
                        hint = WorkStatus.of(job, Talk.catalog).action
                        if (w.count % 3 == 1) feedback(w.delegation, "Zwischenstand, Auftrag läuft: $line", false)
                    }
                    // Older gateways ignore waitMs. Pace those reads without adding a sleep
                    // after an actual long poll, and keep each run strictly single-flight.
                    val elapsed = SystemClock.elapsedRealtime() - start
                    val pace = when {
                        w.count == 1 -> 0L
                        w.count < 18 -> 700L
                        else -> 1850L
                    }
                    later((pace - elapsed).coerceAtLeast(0L)) { poll(w) }
                }
            }, {
                if (it is Problem && it.code in setOf("unpaired", "t3_not_found", "run_missing", "t3_forbidden")) {
                    watches.remove(w.key)
                    jobs.unavailable(w.key)
                    hint = it.display()
                    feedback(w.delegation, hint, true)
                    Talk.notifyUi()
                    return@observe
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
        if (ended || !callReady || finishing) return
        if (disconnected || navigation) {
            if (speak) pendingSpeech.addLast(delegation to text)
            return
        }
        if (phone != null) {
            if (speak && text.isNotBlank()) phone.speak(text)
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
        syncMic()
        if (phone != null) {
            phone.playout(!paused)
            if (!paused) flush()
            Talk.notifyUi()
            return
        }
        if (paused) {
            interruptedSpeech = SystemClock.elapsedRealtime() < speakingUntil
            peer.playout(false)
        } else {
            peer.playout(true)
            farewell?.resume(SystemClock.elapsedRealtime())
            if (interruptedSpeech && pendingSpeech.isEmpty() && !muted && callReady) {
                feedback(null, "Navigation interrupted the last sentence. Briefly repeat the point that was missed in the selected language. Do not start a new task.", true)
            }
            interruptedSpeech = false
            flush()
        }
        Talk.notifyUi()
    }

    fun toggleMute() {
        if (ended || finishing) return
        muted = !muted
        syncMic()
        if (rtc != null && callReady) wire?.mute(muted)?.let(peer::send)
        Talk.notifyUi()
    }

    private fun startCostGuard() {
        val tracker = costTracker ?: return
        val m = meter ?: return
        fun tick() {
            if (ended || finishing) return
            val now = SystemClock.elapsedRealtime()
            val policy = tracker.policy
            if (policy.autoHangupIdleMin > 0 && busy == 0 && !camera.active && lastActivityMs > 0L) {
                val idleMs = now - lastActivityMs
                if (idleMs >= policy.autoHangupIdleMin * 60_000L) {
                    end("Automatisch beendet nach ${policy.autoHangupIdleMin} Min Stille.")
                    return
                }
            }
            if (policy.cameraReminderMin > 0 && camera.sending && videoSinceMs > 0L && !cameraReminded) {
                if (now - videoSinceMs >= policy.cameraReminderMin * 60_000L) {
                    cameraReminded = true
                    hint = "Kamera seit ${policy.cameraReminderMin} Min aktiv (+0,02 $/Min)"
                    feedback(null, "Kurzer Hinweis: Die Kamera läuft seit ${policy.cameraReminderMin} Minuten.", false)
                    Talk.notifyUi()
                }
            }
            val liveSnap = m.snapshot()
            if (liveSnap != null) {
                val scopeKey = if (policy.currentKeyOnly) keyFingerprint else null
                val stats = tracker.summary(scopeKey, extraLiveUsd = liveSnap.costUsd,
                    extraLiveActiveSec = liveSnap.activeSec, extraLiveVideoSec = liveSnap.videoSec)
                val maxRatio = listOfNotNull(
                    policy.dailyLimitUsd?.let { stats.todayUsd / it },
                    policy.monthlyLimitUsd?.let { stats.monthUsd / it },
                ).maxOrNull() ?: 0.0
                if (maxRatio >= 1.0 && !warnedBudget100) {
                    warnedBudget100 = true
                    hint = "Budgetlimit erreicht (${CostTracker.formatUsd(stats.todayUsd)} heute)"
                    Talk.notifyUi()
                } else if (maxRatio >= 0.80 && !warnedBudget80) {
                    warnedBudget80 = true
                    hint = "Budget zu ${(maxRatio * 100).toInt()} % genutzt"
                    Talk.notifyUi()
                }
            }
            later(15_000L, ::tick)
        }
        later(15_000L, ::tick)
    }

    override fun failed(message: String) { if (!ended) end(message) }

    fun close() {
        if (ended) return
        ended = true
        camera.stop(notify = false)
        camera.host = null
        join.cancel()
        main.removeCallbacksAndMessages(this)
        watches.values.forEach { it.cancel.cancel() }
        watches.clear()
        pendingTurns.clear()
        finishedTurns.clear()
        delegatedTurns.clear()
        cameraTurns.clear()
        pendingSpeech.clear()
        phone?.close()
        val tracker = costTracker
        val callMeter = meter
        callMeter?.finish()?.let { initial ->
            tracker?.recordCall(initial)
        }
        val activeWire = wire
        val expectFinal = callReady && !meterRecordedFinal && activeWire != null
        val onFinal: ((String) -> Unit)? = if (expectFinal && tracker != null && callMeter != null) {
            { payload ->
                val event = activeWire.accept(payload) as? LiveEvent.Closed
                if (event != null) {
                    callMeter.onUsage(event.usageSeconds, event.activeSeconds, event.pausedSeconds, isFinal = true)
                    callMeter.snapshot()?.let { finalRecord ->
                        tracker.recordCall(finalRecord)
                        Talk.notifyUi()
                    }
                }
            }
        } else null
        rtc?.shutdown(if (expectFinal) activeWire?.close() else null, onFinal)
    }

    private companion object {
        const val COMMAND_PAUSE = 1150L
        val addressesT3 = Regex("""^\s*(?:t\s*(?:3|drei|three))\b[\s,.:!-]+\S""", RegexOption.IGNORE_CASE)
        val immediateEnd = Regex("\\b(?:auflegen|leg(?:e)? (?:jetzt |sofort |bitte )*auf|beenden|beende|stoppe|hang up|end (?:this |the )?call|sofort)\\b")
        val hangUpPattern = Regex("(?:(?:purple prompt|t3 talk|bitte|okay|ok|danke(?: dir| sehr|schön| schoen| schön)?|vielen dank|alles klar|alles gut|passt|super|prima|perfekt|gut|so|ja|jetzt|sofort|dann|also|und|das war s|das wars|das reicht|fertig|bis dann) )*" +
            "(?:(?:leg(?:e)? (?:jetzt |sofort |bitte )*auf|auflegen|(?:beende|stoppe) (?:bitte )?(?:das |unser |dieses )?" +
            "(?:gespräch|gespraech|telefonat|den anruf)|(?:gespräch|gespraech|anruf) beenden|hang up|end (?:this |the )?call)" +
            "|tschü+ss?(?:i|chen)?|tschue+ss?(?:i|chen)?|tschö+|tschoe+|tsch[au]+|ciao|auf wiedersehen|auf wiederhören|mach s gut|machs gut|bis bald|bis morgen|bis gleich|bis dann|bis später|gute nacht|schönen (?:tag|abend|nachmittag)(?: noch)?|goodbye|bye(?: bye)?|see you(?: later)?)" +
            "(?: (?:jetzt|sofort|bitte|danke(?: dir)?|tschüss|tschüssi|tschö|ciao|bis bald|bis morgen|bis dann|bis später|gute nacht|noch|purple prompt|t3 talk|für heute|mach s gut|machs gut))*")
    }
}
