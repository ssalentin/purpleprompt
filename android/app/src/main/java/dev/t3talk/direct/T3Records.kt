package dev.t3talk.direct

import android.os.CancellationSignal
import dev.t3talk.*
import org.json.JSONArray
import org.json.JSONObject

internal fun obj(vararg values: Pair<String, Any?>) = JSONObject().apply {
    values.forEach { (name, value) -> if (value != null) put(name, value) }
}
internal fun JSONObject.string(name: String): String? = (opt(name) as? String)?.takeIf(String::isNotBlank)
internal fun JSONObject.rows(name: String): List<JSONObject> = optJSONArray(name)?.let { array ->
    (0 until array.length()).mapNotNull(array::optJSONObject)
}.orEmpty()
internal fun JSONObject.texts(name: String) = optJSONArray(name)?.let { array ->
    (0 until array.length()).mapNotNull { array.opt(it) as? String }
}.orEmpty()
internal fun JSONObject.next(name: String, previous: Int = 0): Int? =
    (opt(name) as? Number)?.toInt()?.takeIf { it > previous }

internal fun String.plainSpeech(): String = replace(Regex("""(?s)```.*?(?:```|$)"""), " ")
    .replace(Regex("""!?\[([^\]\n]*)\]\([^)\n]*\)"""), "$1")
    .replace(Regex("""(?m)^\s*(?:#{1,6}\s+|>\s*|[-+*]\s+(?:\[[ xX]]\s*)?)"""), "")
    .replace(Regex("""\*\*|__|~~|`"""), "")
    .replace(Regex("""\s+"""), " ").trim().take(1800)

/** Decode the public, versioned T3 tools. No database or undocumented T3 client API. */
internal class T3Records(private val mcp: DirectTransport) {
    @Volatile private var known: List<Project> = emptyList()

    fun projects(): List<Project> {
        val projects = linkedMapOf<String, Project>()
        var cursor = 0
        do {
            val p = mcp.call("t3_project_list", obj("limit" to 100, "cursor" to cursor))
            for (record in p.rows("projects")) {
                if (record.string("deletedAt") != null || record.string("archivedAt") != null) continue
                val id = record.string("id") ?: continue
                projects[id] = Project(
                    id,
                    record.string("title") ?: continue,
                    parseDefaultModel(record.optJSONObject("defaultModelSelection")),
                )
            }
            cursor = p.next("nextCursor", cursor) ?: break
        } while (cursor < 50000)
        if (projects.isEmpty()) throw Problem("no_projects", "Lege zuerst ein Projekt in T3 Code an.")
        return projects.values.toList().also { known = it }
    }

    private fun parseProviders(caps: JSONObject): List<Agent> {
        val choices = mutableListOf<Agent>()
        for (provider in caps.rows("providers")) {
            if (!provider.optBoolean("canRunChildTask")) continue
            val instance = provider.string("providerInstanceId") ?: continue
            for (model in provider.rows("models")) {
                val name = model.string("id") ?: continue
                val level = selectEffortOption(model.rows("options"))
                choices += Agent(instance, name, model.string("label") ?: name, level?.texts("values").orEmpty(),
                    level?.string("default"), effortId = level?.string("id"), favorite = model.optBoolean("favorite"))
            }
        }
        return choices
    }

    fun capabilities(): Pair<List<Agent>, String> {
        val caps = mcp.call("orchestrator_capabilities", obj())
        return parseProviders(caps) to (caps.string("runtimeMode") ?: "T3-Standard")
    }

    fun lookupModel(provider: String, model: String): Agent? {
        val caps = mcp.call("orchestrator_capabilities", obj("search" to model))
        return parseProviders(caps).firstOrNull { it.provider == provider && it.model == model }
    }

    fun read(thread: String, view: String = "messages", limit: Int = 1, chars: Int = 180,
             cancel: CancellationSignal? = null) =
        mcp.call("t3_thread_read", obj("threadId" to thread, "view" to view, "limit" to limit,
            "maxCharsPerItem" to chars, "runLimit" to if (limit > 14) 50 else 5), cancel)

    private fun summary(t: JSONObject, fallback: String = "unknown"): Job {
        val project = t.string("projectId").orEmpty()
        val parent = t.string("parentThreadId").takeIf { (t.string("relationshipToParent") ?: "subagent") == "subagent" }
        return Job(t.getString("threadId"), t.string("title") ?: "T3 Code", t.string("status") ?: fallback,
            project, displayProject(known.find { it.id == project }?.title ?: "T3"), t.string("model").orEmpty(),
            t.string("activeRunId") ?: t.string("latestRunId"), t.string("updatedAt").orEmpty(), "", "",
            t.optInt("pendingRequestCount") > 0, emptyList(), t.string("link"), t.optJSONArray("pendingBackgroundTasks")?.length() ?: 0,
            parent, t.optBoolean("settled"), !t.isNull("blockedOnThreadWait") && t.opt("blockedOnThreadWait") != false)
    }

    private fun page(cursor: Int, project: String?, active: Boolean, settled: Boolean?): JSONObject {
        val filter = project?.takeUnless { it.isBlank() || it == "auto" }
        val args = obj("projectId" to filter, "allProjects" to (filter == null), "cursor" to cursor,
            "limit" to if (active) 100 else 40, "settled" to settled)
        if (active) args.put("includeSubagents", true).put("statuses",
            JSONArray(listOf("preparing", "queued", "starting", "running", "waiting")))
        return mcp.call("t3_thread_list", args)
    }

    fun active(project: String?): List<Job> {
        val jobs = linkedMapOf<String, Job>()
        var cursor = 0
        do {
            val data = page(cursor, project, true, null)
            data.rows("threads").map { summary(it) }.filter { it.live }.forEach { jobs[it.id] = it }
            cursor = data.next("nextCursor", cursor) ?: break
        } while (cursor < 50000)
        return jobs.values.toList()
    }

    fun threads(query: String, project: String?, cursor: Int, settled: Boolean?): JobPage {
        if (query.isNotBlank()) {
            val res = mcp.call("t3_thread_search", obj("query" to query, "projectId" to project?.takeUnless { it == "auto" }, "limit" to 40))
            return JobPage(res.rows("matches").map { summary(it, "found") }, null, 0)
        }
        val jobs = linkedMapOf<String, Job>()
        val page = page(cursor, project, false, settled)
        if (cursor == 0 && settled != true) active(project).forEach { jobs[it.id] = it }
        page.rows("threads").map { summary(it) }.forEach { jobs.putIfAbsent(it.id, it) }
        return JobPage(jobs.values.toList(), page.next("nextCursor", cursor),
            jobs.values.count { it.parent == null && it.phase == JobPhase.RUNNING })
    }

    fun pending(thread: String, cancel: CancellationSignal? = null): JSONObject? {
        val list = mcp.call("t3_pending_request", obj("threadId" to thread, "action" to "list"), cancel)
        val id = list.texts("requestIds").firstOrNull() ?: return null
        return mcp.call("t3_pending_request", obj("threadId" to thread, "requestId" to id, "action" to "read"), cancel)
    }

    private fun activity(i: JSONObject, full: Boolean): ActivityLine? {
        val kind = i.string("type") ?: return null
        val status = i.string("status").orEmpty()
        // Never expose tool arguments, reasoning, credentials or command output.
        val message = when (kind) {
            "assistant_message" -> i.string("text") ?: return null
            "web_search", "web_search_call" -> "Websuche"
            "command_execution" -> if (status == "running") "Befehl läuft" else "Befehl ausgeführt"
            "file_change", "file_edit" -> "Dateien bearbeiten"
            "file_read" -> "Dateien lesen"
            "image_generation" -> "Bild erstellen"
            "browser_action" -> "Webseite aufrufen"
            "subagent", "subagent_task", "delegated_task" -> "Unterauftrag"
            "user_input_request", "user_input" -> "Rückfrage"
            "mcp_tool", "dynamic_tool", "custom_tool_call", "tool_call", "mcp_tool_call" -> "Werkzeugaufruf"
            "compaction" -> "Kontext verdichten"
            "plan" -> "Planung"
            else -> return null
        }
        val continuation = full && kind == "assistant_message" && i.optBoolean("textTruncated")
        return ActivityLine(if (full) message else message.plainSpeech().take(280), i.string("updatedAt").orEmpty(),
            kind, i.string("itemId").takeIf { continuation }, i.next("nextTextOffset").takeIf { continuation }, status)
    }

    fun detail(thread: String, run: String?, full: Boolean, cancel: CancellationSignal? = null): Job {
        val page = read(thread, "activity", if (full) 40 else 14, if (full) 6000 else 1200, cancel)
        val t = page.getJSONObject("thread")
        val item = summary(t)
        if (item.id != thread) throw Problem("invalid", "T3 meldet einen anderen Thread.")
        val selected = run ?: item.runId
        val chosen = page.rows("recentRuns").find { it.string("runId") == selected }
        val latest = selected == t.string("latestRunId") || selected == t.string("activeRunId")
        if (selected != null && !latest && chosen == null) throw Problem("run_missing", "Dieser Lauf ist nicht mehr in der aktuellen Historie.")
        val status = if (!latest && chosen != null) chosen.string("status") ?: item.status else item.status
        val waiting = latest && item.waiting
        fun entries(data: JSONObject) = data.rows("items").filter { selected == null || it.string("runId") == selected }
        fun last(rows: List<JSONObject>) = rows.lastOrNull { it.string("type") == "assistant_message" && it.string("text") != null }
        val rows = entries(page)
        var answer = last(rows)
        if (full || (answer == null && (status !in listOf("running", "starting", "queued", "preparing") || waiting))) {
            answer = last(entries(read(thread, "messages", 16, if (full) 20000 else 4000, cancel))) ?: answer
        }
        val question = if (waiting) pending(thread, cancel)?.rows("questions")?.firstOrNull()?.let(::ask) else null
        val message = answer?.string("text").orEmpty()
        val result = when {
            waiting -> question ?: "Eine Freigabe wartet in T3 Code."
            status == "failed" -> "T3 meldet einen Fehler. $message"
            status in listOf("cancelled", "interrupted", "rolled_back") -> "Der Auftrag wurde gestoppt."
            else -> message.ifEmpty { item.title + " · " + item.copy(status = status).state }
        }
        return item.copy(status = status, runId = selected,
            model = chosen?.string("executedModel") ?: chosen?.string("model") ?: item.model, waiting = waiting,
            blocked = latest && item.blocked, text = result.plainSpeech(), answer = if (full) message else "",
            activity = rows.mapNotNull { activity(it, full) }.takeLast(12), history = full, question = question,
            answerId = answer?.string("itemId"), answerNext = answer?.next("nextTextOffset")?.takeIf { answer.optBoolean("textTruncated") })
    }

    fun history(thread: String, before: Int?, itemId: String?, offset: Int?): Dialogue {
        val page = mcp.call("t3_thread_read", obj("threadId" to thread, "view" to "messages",
            "beforePosition" to before, "itemId" to itemId, "textOffset" to offset,
            "maxCharsPerItem" to 20000, "limit" to if (itemId == null) 8 else 1, "runLimit" to 1))
        val messages = page.rows("items").mapNotNull { i ->
            val kind = i.string("type")
            val id = i.string("itemId") ?: return@mapNotNull null
            if (kind !in setOf("user_message", "assistant_message") || (itemId != null && itemId != id)) return@mapNotNull null
            Message(id, i.string("text") ?: return@mapNotNull null, kind == "user_message", i.string("updatedAt").orEmpty(),
                i.next("nextTextOffset", offset ?: 0).takeIf { i.optBoolean("textTruncated") })
        }
        return Dialogue(messages, page.next("earlierPosition")?.takeIf { itemId == null && (before == null || it < before) })
    }
}
