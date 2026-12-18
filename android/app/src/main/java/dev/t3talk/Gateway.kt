package dev.t3talk

import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import dev.t3talk.security.BootstrapCache
import dev.t3talk.security.DeviceCredentials
import dev.t3talk.security.PairingData
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal val main by lazy { Handler(Looper.getMainLooper()) }
private val workers = Executors.newFixedThreadPool(6)
// Waiting for completion must never occupy the workers for the next command or voice call.
private val observers = Executors.newFixedThreadPool(8)

internal fun <T> async(block: () -> T, done: (Result<T>) -> Unit) {
    execute(workers, block, done)
}

internal fun <T> observe(block: () -> T, done: (Result<T>) -> Unit) {
    execute(observers, block, done)
}

private fun <T> execute(pool: java.util.concurrent.Executor, block: () -> T, done: (Result<T>) -> Unit) {
    pool.execute {
        val result = runCatching(block)
        main.post { done(result) }
    }
}

internal fun Throwable?.display(): String = when (this) {
    is Problem -> message ?: "Verbindung fehlgeschlagen."
    is java.net.SocketTimeoutException -> "Der Server braucht länger. Schau in den Aufträgen nach."
    is javax.net.ssl.SSLException -> "Die sichere Verbindung ist fehlgeschlagen. Serveradresse prüfen."
    is IOException -> "Server nicht erreichbar. Prüfe Internet und privates Netzwerk."
    else -> "Verbindung fehlgeschlagen. Bitte erneut versuchen."
}

internal class Problem(val code: String, message: String) : IOException(message)
internal data class Project(val id: String, val title: String) {
    val free get() = title.trim().equals("No project", ignoreCase = true)
}
internal data class Agent(
    val provider: String, val model: String, val label: String,
    val levels: List<String> = emptyList(), val defaultLevel: String? = null, val effort: String? = null,
    val effortId: String? = null,
) {
    val display get() = if (effort == null) label else "$label · $effort"
}
internal data class Catalog(
    val projects: List<Project>,
    val defaultProject: String,
    val models: List<Agent>,
    val mode: String,
    val voices: List<String>,
    val access: String,
    val liveModels: List<String> = emptyList(),
    val mainThreads: Map<String, String>? = null,
    val liveVideo: Boolean = false,
    val frameCheck: Boolean = false,
    val instantConnect: Boolean = false,
) {
    fun project(id: String) = if (id == "auto") "Automatisch" else
        projects.firstOrNull { it.id == id }?.title?.let(::displayProject) ?: "Projekt wählen"

    fun isFree(id: String) = projects.any { it.id == id && it.free }
    val source get() = when (mode) {
        "chatgpt" -> "ChatGPT-Abo"
        "android" -> "Android"
        else -> "OpenAI API"
    }
}

internal fun displayProject(title: String) = when (title.lowercase()) {
    "personal-assistant" -> "Personal Assistant"
    "no project" -> "No Project"
    "purpleprompt" -> "Purple Prompt"
    "t3talk" -> "T3 Talk"
    else -> title.replaceFirstChar { it.uppercase() }
}
internal data class ActivityLine(val text: String, val time: String, val kind: String,
    val id: String? = null, val next: Int? = null, val status: String = "")
internal data class Message(val id: String, val text: String, val user: Boolean, val time: String, val next: Int?)
internal data class Dialogue(val messages: List<Message>, val earlier: Int? = null)
internal enum class JobPhase { RUNNING, WAITING, FINISHED, STOPPED, FAILED, UNKNOWN }

internal data class Job(
    val id: String, val title: String, val status: String, val projectId: String,
    val project: String, val model: String, val runId: String?, val updatedAt: String,
    val text: String, val answer: String, val waiting: Boolean, val activity: List<ActivityLine>,
    val link: String?, val children: Int, val parent: String?, val settled: Boolean = false,
    val blocked: Boolean = false, val history: Boolean = false, val question: String? = null,
    val answerId: String? = null, val answerNext: Int? = null, val subject: String? = null, val revision: String? = null,
) {
    // The main thread has one stable title across many different voice requests.
    val taskTitle get() = subject?.takeIf { it.isNotBlank() } ?: title.removePrefix("Purple Prompt · ").removePrefix("T3 Talk · ").ifBlank { project }

    // All views and counters use the same mutually exclusive category for a run.
    val phase get() = when {
        status == "failed" -> JobPhase.FAILED
        status in setOf("cancelled", "interrupted", "rolled_back") -> JobPhase.STOPPED
        waiting || blocked || status == "queued" || status == "waiting" -> JobPhase.WAITING
        status == "running" || status == "starting" || status == "preparing" -> JobPhase.RUNNING
        status == "completed" || status == "idle" -> JobPhase.FINISHED
        else -> JobPhase.UNKNOWN
    }
    val live get() = phase == JobPhase.RUNNING || phase == JobPhase.WAITING
    val state get() = when {
        phase == JobPhase.FAILED -> "Fehler"
        phase == JobPhase.STOPPED -> "Gestoppt"
        waiting -> "Rückfrage"
        blocked -> "Wartet auf eine Aufgabe"
        status == "waiting" -> "Wartet"
        status == "queued" -> "Warteschlange"
        status == "preparing" || status == "starting" -> "Startet"
        status == "running" -> "Läuft"
        status == "found" -> "Treffer"
        phase == JobPhase.UNKNOWN -> "Status offen"
        settled -> "Erledigt · abgelegt"
        else -> "Fertig"
    }
}
internal data class JobPage(val jobs: List<Job>, val next: Int?, val active: Int)
internal data class Dispatch(val id: String?, val runId: String?, val text: String, val watching: Boolean,
    val projectId: String? = null, val autoSettle: Boolean = false, val source: String? = null, val main: Boolean = false,
    val title: String? = null, val subject: String? = null)
internal data class Answer(val sdp: String, val subscription: Boolean) {
    override fun toString() = "Answer(subscription=$subscription)"
}
internal class ConnectionTicket(val sdp: String, val validForMs: Long)
internal data class Selection(val projectId: String, val agent: Agent?, val threadId: String? = null,
    val autoSettle: String = "off", val threadMode: String? = null, val fallbackProjectId: String? = null)
internal fun id() = UUID.randomUUID().toString()

private fun JSONObject.cursor(key: String) = optInt(key, -1).takeIf { it > 0 }
private fun JSONObject.str(key: String) = (opt(key) as? String)?.takeIf(String::isNotBlank)
private fun <T> JSONArray?.items(block: (JSONObject) -> T): List<T> =
    if (this == null) emptyList() else List(length()) { block(getJSONObject(it)) }

private fun job(r: JSONObject) = Job(
    r.getString("id"), r.getString("title"), r.getString("status"), r.getString("projectId"),
    displayProject(r.optString("project", "T3")), r.str("model") ?: "", r.str("runId"), r.str("updatedAt").orEmpty(),
    r.str("text").orEmpty(), r.str("answer").orEmpty(), r.optBoolean("waiting"),
    r.optJSONArray("activity").items { ActivityLine(it.getString("text"), it.optString("time"), it.optString("kind"), it.str("id"), it.cursor("next"), it.str("status").orEmpty()) },
    r.str("link"), r.optInt("children"), r.str("parent"), r.optBoolean("settled"), r.optBoolean("blocked"),
    r.optBoolean("history"), r.str("question"), r.str("answerId"), r.cursor("answerNext"), revision = r.str("revision"),
)

internal interface TalkApi {
    val address: String
    fun catalog(): Catalog
    fun freshCatalog(): Catalog = catalog()
    fun checkAccess(): String = freshCatalog().mode
    fun serviceVersion(): String? = null
    fun describe(jpeg: ByteArray, cancel: CancellationSignal): String = error("No image service")
    fun createSession(sdp: String, voice: String, direct: Boolean, speech: Speech): Answer
    fun prepareConnection(sdp: String, voice: String, direct: Boolean, speech: Speech, cancel: CancellationSignal):
        ConnectionTicket = error("No Instant Connect support")
    fun connect(sdp: String, voice: String, direct: Boolean, speech: Speech, cancel: CancellationSignal, expectedMode: String?): Answer =
        createSession(sdp, voice, direct, speech)
    fun voices(language: String, apply: String? = null): VoiceList
    fun threads(query: String = "", project: String? = null, cursor: Int = 0, settled: Boolean? = null): JobPage
    fun detail(thread: String, run: String? = null, full: Boolean = false): Job
    fun history(thread: String, before: Int? = null, item: String? = null, offset: Int? = null): Dialogue =
        Dialogue(emptyList())
    fun watch(thread: String, run: String?, waitMs: Int, cancel: CancellationSignal, known: String? = null): Job =
        detail(thread, run)
    fun dispatch(session: String, key: String, target: Selection, message: String, context: String, direct: Boolean = false): Dispatch
    fun setMain(projectId: String, threadId: String?)
    fun interrupt(job: Job): Unit
    fun revoke(): Unit
}

/** Optional paired voice service. WebRTC audio goes separately to GPT-Live. */
internal class Gateway(internal val device: DeviceCredentials, private val cache: BootstrapCache? = null) : TalkApi {
    override val address get() = device.baseUrl
    private fun get(path: String, params: Map<String, String?> = emptyMap()) =
        request(address, path, device.token, params = params)

    fun cachedCatalog(): Catalog? = runCatching {
        val parsed = parseCatalog(JSONObject(cache?.load() ?: return null))
        parsed.takeIf { c -> c.voices.isNotEmpty() && c.projects.any { it.id == c.defaultProject } }
    }.getOrNull()

    override fun serviceVersion(): String? = try {
        get("version").str("version")
    } catch (e: Problem) {
        if (e.code == "not_found") null else throw e // Services through 0.7 lack this endpoint.
    }

    override fun catalog() = bootstrap(emptyMap())
    override fun freshCatalog() = bootstrap(mapOf("fresh" to "1"))

    private fun bootstrap(options: Map<String, String>): Catalog {
        val data = get("bootstrap", options)
        val catalog = parseCatalog(data)
        cache?.store(JSONObject(data, arrayOf("projects", "defaultProjectId", "models", "mode", "voices",
            "access", "liveModels", "liveVideo", "frameCheck", "mainThreads")).toString())
        return catalog
    }

    private fun parseCatalog(r: JSONObject): Catalog {
        if (r.optString("mode") !in setOf("chatgpt", "api"))
            throw Problem("voice_mode", "Dieser Server stellt keinen GPT-Live-Zugang bereit.")
        val voices = r.getJSONArray("voices")
        return Catalog(
            r.getJSONArray("projects").items { Project(it.getString("id"), it.getString("title")) },
            r.getString("defaultProjectId"),
            r.optJSONArray("models").items {
                val option = it.optJSONArray("options")?.optJSONObject(0)
                val levels = option?.optJSONArray("values")
                Agent(it.getString("provider"), it.getString("model"), it.getString("label"),
                    if (levels == null) emptyList() else List(levels.length()) { n -> levels.getString(n) },
                    option?.str("default"))
            },
            r.getString("mode"), List(voices.length()) { voices.getString(it) }, r.getString("access"),
            r.optJSONArray("liveModels")?.let { values -> List(values.length()) { values.getString(it) } }.orEmpty(),
            r.optJSONArray("mainThreads")?.items { it.getString("projectId") to it.getString("threadId") }?.toMap(),
            r.optString("liveVideo") == "h264", r.optBoolean("frameCheck"), r.optBoolean("instantConnect"),
        )
    }

    override fun voices(language: String, apply: String?): VoiceList {
        val r = if (apply == null) get("voices", mapOf("language" to language)) else
            request(address, "voice", device.token, JSONObject().put("language", language)
                .put("scope", "chatgpt-account").put("voice", apply))
        return VoiceList(r.getString("scope") == "account", r.getString("selected"),
            r.getJSONArray("voices").items {
                SpokenVoice(it.getString("id"), it.getString("name"), it.optString("accent"),
                    it.str("preview")?.takeIf { url -> previewUrl.matches(url) })
            })
    }

    override fun describe(jpeg: ByteArray, cancel: CancellationSignal): String {
        cancel.throwIfCanceled()
        val image = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)
        return request(address, "camera/describe", device.token,
            JSONObject().put("intent", "describe-frame").put("image", image), cancel = cancel)
            .getString("description").trim().also { require(it.length in 1..900) }
    }

    override fun createSession(sdp: String, voice: String, direct: Boolean, speech: Speech): Answer =
        connect(sdp, voice, direct, speech, CancellationSignal(), null)

    private fun offer(sdp: String, voice: String, direct: Boolean, speech: Speech, mode: String?) =
        JSONObject().put("sdp", sdp).put("voice", voice).put("direct", direct)
            .put("speech", speech.forSession()).put("mode", mode)

    override fun prepareConnection(sdp: String, voice: String, direct: Boolean, speech: Speech, cancel: CancellationSignal): ConnectionTicket {
        val r = request(address, "connection", device.token, offer(sdp, voice, direct, speech, "api"), cancel = cancel)
        val answer = r.getString("sdp")
        require(answer.startsWith("v=0") && answer.length <= 262144 &&
            answer.contains("\nm=audio ") && answer.contains("\nm=application "))
        return ConnectionTicket(answer, r.getLong("validForMs"))
    }

    override fun connect(sdp: String, voice: String, direct: Boolean, speech: Speech, cancel: CancellationSignal, expectedMode: String?): Answer {
        val r = request(address, "session", device.token, offer(sdp, voice, direct, speech, expectedMode), cancel = cancel)
        return Answer(r.getString("sdp"), r.getString("mode") == "chatgpt")
    }

    override fun threads(query: String, project: String?, cursor: Int, settled: Boolean?): JobPage {
        val r = get("threads", mapOf("q" to query, "project" to project, "cursor" to cursor.toString(),
            "settled" to settled?.let { if (it) "1" else "0" }))
        return JobPage(r.getJSONArray("threads").items(::job),
            if (r.isNull("nextCursor")) null else r.optInt("nextCursor"), r.optInt("activeCount"))
    }

    override fun detail(thread: String, run: String?, full: Boolean): Job =
        job(get("thread", mapOf("id" to thread, "run" to run, "full" to if (full) "1" else "0")))

    override fun history(thread: String, before: Int?, item: String?, offset: Int?): Dialogue {
        val page = get("messages", mapOf("id" to thread, "before" to before?.toString(),
            "item" to item, "offset" to offset?.toString()))
        return Dialogue(page.getJSONArray("messages").items {
            Message(it.getString("id"), it.getString("text"), it.getBoolean("user"), it.str("time").orEmpty(), it.cursor("next"))
        }, page.cursor("earlier"))
    }

    override fun watch(thread: String, run: String?, waitMs: Int, cancel: CancellationSignal, known: String?): Job =
        job(request(address, "thread", device.token, params = mapOf(
            "id" to thread, "run" to run, "waitMs" to waitMs.toString(), "known" to known,
        ), cancel = cancel))

    override fun dispatch(session: String, key: String, target: Selection, message: String, context: String, direct: Boolean): Dispatch {
        val payload = JSONObject().put("sessionId", session).put("requestId", key).put("projectId", target.projectId)
            .put("threadId", target.threadId).put("message", message).put("context", context.takeIf(String::isNotBlank))
            .put("provider", target.agent?.provider).put("model", target.agent?.model)
            .put("threadMode", target.threadMode).put("fallbackProjectId", target.fallbackProjectId)
            .put("effort", target.agent?.effort).put("direct", direct).put("autoSettle", target.autoSettle)
        val r = request(address, "dispatch", device.token, payload)
        return Dispatch(r.str("threadId"), r.str("runId"), r.getString("text"), r.getBoolean("watching"),
            r.str("projectId"), r.optBoolean("autoSettle"), r.str("source"), r.optBoolean("main"), r.str("title"), r.str("subject"))
    }

    override fun setMain(projectId: String, threadId: String?) {
        val response = request(address, "main-thread", device.token, JSONObject()
            .put("projectId", projectId).put("threadId", threadId ?: JSONObject.NULL))
        if (response.str("projectId") != projectId || response.str("threadId") != threadId)
            throw Problem("main", "Der Server hat die Zuordnung nicht bestätigt.")
    }

    override fun interrupt(job: Job) {
        request(address, "interrupt", device.token, JSONObject()
            .put("threadId", job.id).put("requestId", id()).put("runId", job.runId))
    }

    override fun revoke() { request(address, "device", device.token, delete = true) }

    companion object {
        private val previewUrl = Regex("""https://persistent\.oaistatic\.com/voice/previews/[\w.-]+\.m4a""")
        private val client = OkHttpClient.Builder()
            .connectTimeout(9, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS).followSslRedirects(false).followRedirects(false)
            .retryOnConnectionFailure(false).build()

        fun pair(data: PairingData): DeviceCredentials {
            val r = request(data.baseUrl, "pair", null,
                JSONObject().put("code", data.code).put("name", Build.MODEL.take(60)))
            return DeviceCredentials(data.baseUrl, r.getString("token"))
        }

        private fun request(base: String, endpoint: String, token: String?, body: JSONObject? = null,
                            params: Map<String, String?> = emptyMap(), delete: Boolean = false,
                            cancel: CancellationSignal? = null): JSONObject {
            val url = "$base/v1/$endpoint".toHttpUrl().newBuilder()
            params.forEach { (key, value) -> if (value != null) url.addQueryParameter(key, value) }
            val builder = Request.Builder().url(url.build()).header("Accept", "application/json")
            if (token != null) builder.header("Authorization", "Bearer $token")
            if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
            if (delete) builder.delete()
            val call = client.newCall(builder.build())
            cancel?.setOnCancelListener { call.cancel() }
            try {
                cancel?.throwIfCanceled()
                call.execute().use { response ->
                    val source = response.body.source()
                    if (source.request(2L * 1024 * 1024 + 1)) throw Problem("size", "Die Antwort ist zu groß.")
                    val obj = runCatching { JSONObject(source.readUtf8()) }.getOrNull()
                    if (!response.isSuccessful) {
                        throw Problem(obj?.str("error") ?: "http", obj?.str("message")?.take(240)
                            ?: "Der Server antwortet mit HTTP " + response.code + ".")
                    }
                    return obj ?: throw Problem("invalid", "Diese Adresse ist kein Purple Prompt Server.")
                }
            } finally {
                cancel?.setOnCancelListener(null)
            }
        }
    }
}
