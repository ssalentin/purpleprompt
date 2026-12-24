package dev.t3talk

import android.os.Looper
import org.json.JSONObject
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** All visible fixture data is fictional. Never use a paired server for UI and call tests. */
internal class DemoApi(val subscription: Boolean = true) : TalkApi {
    override val address = "https://talk.example.org"
    val submitted = CopyOnWriteArrayList<Pair<Selection, String>>()
    val contexts = CopyOnWriteArrayList<String>()
    val regenerated = CopyOnWriteArrayList<String>()
    val conversations = CopyOnWriteArrayList<String>()
    val jobs = listOf(
        job("one", "Build für Android prüfen", "Purple Prompt", "Gemini Neon", "running"),
        job("two", "Fehler bei der Anmeldung finden", "Webshop", "GPT-6.3 Astra", "running"),
        job("three", "Termine für morgen zusammenfassen", "Personal Assistant", "GPT-6.3 Astra", "completed"),
        job("four", "Release Notes schreiben", "Purple Prompt", "Gemini Carbon", "completed"),
    )
    @Volatile var result: Job? = null
    var receiptSubject: String? = null
    var readPage: (String, Int?, String?, Int?) -> Dialogue = { _, _, _, _ -> Dialogue(emptyList()) }
    override fun history(thread: String, before: Int?, item: String?, offset: Int?) = readPage(thread, before, item, offset)
    var revoked = false
    val mainThreads = mutableMapOf<String, String>()
    var fetchProjects: () -> Catalog = { catalog() }
    override fun freshCatalog() = fetchProjects()
    override fun catalog() = Catalog(
        listOf(Project("personal", "personal-assistant"), Project("shop", "Webshop"), Project("talk", "Purple Prompt"),
            Project("infra", "Infrastruktur"), Project("docs", "Dokumentation"), Project("free", "No project")),
        "personal", listOf(Agent("codex", "gpt", "GPT-6.3 Astra"), Agent("gemini", "neon", "Gemini Neon")),
        if (subscription) "chatgpt" else "api", listOf(if (subscription) "default" else "marin"), "full-access",
        if (subscription) listOf(LIVE_12, "gpt-live-1.1-codex") else listOf(LIVE_12, "gpt-live-1.1", "gpt-live-1"),
        mainThreads.toMap(), liveVideo = true, frameCheck = subscription,
    )
    private fun job(id: String, title: String, project: String, model: String, status: String) = Job(
        id, title, status, if (project == "Webshop") "shop" else if (project == "Purple Prompt") "talk" else "personal",
        project, model, "run-" + id, "2026-03-16T08:43:00Z", "Die Tests laufen. Ich prüfe noch den signierten Build.",
        "", false, listOf(ActivityLine("Testlauf gestartet", "2026-03-16T08:41:00Z", "command_execution"),
            ActivityLine("Die Tests laufen. Ich prüfe noch den signierten Build.", "2026-03-16T08:43:00Z", "assistant_message")),
        null, 0, null,
    )
    override fun voices(language: String, apply: String?) = VoiceList(subscription, apply ?: "sonna", listOf(
        SpokenVoice("sonna", "Sonna", "Deutsch", null), SpokenVoice("miko", "Miko", "Deutsch", null),
    ))
    override fun createSession(sdp: String, voice: String, direct: Boolean, speech: Speech) = Answer("sample-answer", subscription)
    override fun describe(jpeg: ByteArray, cancel: android.os.CancellationSignal) = "A card showing 7248."
    var listPage: ((String?, Int, Boolean?) -> JobPage)? = null
    override fun threads(query: String, project: String?, cursor: Int, settled: Boolean?) =
        listPage?.invoke(project, cursor, settled) ?: JobPage(jobs.filter { it.title.contains(query, ignoreCase = true) &&
            (settled == null || it.settled == settled) && (project == null || project == it.projectId) }, null, 2)
    override fun detail(thread: String, run: String?, full: Boolean) = result ?: jobs.first { it.id == thread }
    override fun dispatch(session: String, key: String, target: Selection, message: String, context: String, direct: Boolean): Dispatch {
        conversations += session
        submitted += target to message
        contexts += context
        val id = target.threadId ?: "one"
        return Dispatch(id, "run-" + id, "Gestartet in Purple Prompt.", true, subject = receiptSubject)
    }
    override fun setMain(projectId: String, threadId: String?) {
        if (threadId == null) mainThreads.remove(projectId) else mainThreads[projectId] = threadId
    }
    override fun regenerateTitle(thread: String): Boolean {
        regenerated += thread
        return true
    }
    override fun interrupt(job: Job) { result = job.copy(status = "interrupted") }
    override fun revoke() { revoked = true }
}

internal class DemoPeer(override val video: DemoCamera = DemoCamera()) : VoicePeer {
    lateinit var listener: VoiceListener
    val outbound = mutableListOf<JSONObject>()
    var mic = false
    var playing = true
    var gain = 1.0
    override fun gain(multiplier: Double) { gain = multiplier }
    override fun playout(enabled: Boolean) { playing = enabled }
    var closed: String? = null
    var startedEvent = """{"type":"session.started"}"""
    override fun connect() { listener.offer("sample-offer") }
    override fun answer(sdp: String) {
        check(sdp == "sample-answer")
        listener.network(true)
        listener.event(startedEvent)
    }
    override fun microphone(enabled: Boolean) { mic = enabled }
    override fun send(text: String) { outbound += JSONObject(text) }
    override fun shutdown(closeFrame: String?, onFinalEvent: ((String) -> Unit)?) {
        mic = false
        closed = closeFrame
    }
    fun newCall(api: TalkApi, onEnd: (String?) -> Unit = {}) =
        LiveCall(api, api.catalog().voices.first(), { listener = it; this }, {}, onEnd)
}

internal fun advance(ms: Long = 1) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

/** Async gateway calls run on the real worker pool. Only the main looper's clock is virtual. */
internal fun until(condition: () -> Boolean) {
    val timeout = System.nanoTime() + 5_000_000_000L
    while (!condition()) {
        check(System.nanoTime() < timeout) { "Timed out waiting for Android UI" }
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(5)
    }
}

internal fun withCatalog(api: DemoApi) {
    Talk.api = api
    Talk.loading = false
    Talk.error = null
    Talk.catalog = api.catalog()
    Talk.projectId = "personal"
    Talk.agent = null
    Talk.defaultEffort = DEFAULT_EFFORT_LOWEST
    Talk.target = null
    Talk.sideNext = false
    Talk.jobs = api.jobs
    Talk.activeCount = 2
    Talk.notifyUi()
}
