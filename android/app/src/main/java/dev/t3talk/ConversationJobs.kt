package dev.t3talk

/** Only accepted jobs belong here. The global list can refresh matching runs, never add other work. */
internal class ConversationJobs {
    data class Key(val thread: String, val run: String?)
    private val byRun = linkedMapOf<Key, Job>()
    val entries get() = byRun.values.toList().asReversed()
    val size get() = byRun.size
    var revision = 0
        private set

    fun accepted(result: Dispatch, title: String, target: Selection): Key {
        val thread = requireNotNull(result.id)
        val active = byRun.keys.lastOrNull { it.thread == thread && byRun[it]?.live == true }
        val key = when {
            result.runId == null && active != null -> active
            else -> Key(thread, result.runId)
        }
        val project = result.projectId ?: target.projectId
        val old = byRun[key]
        val job = Job(thread, title.take(160), "starting", project, Talk.catalog?.project(project) ?: project,
            target.agent?.display.orEmpty(), result.runId, "", result.text, "", false, emptyList(), null, 0, null)
        byRun[key] = old?.copy(status = "running", waiting = false) ?: job
        revision++
        return key
    }

    /** A continuation or steering request reuses the same run. A new run in the same thread is separate. */
    fun observed(key: Key, job: Job): Key {
        val old = byRun[key] ?: return key
        if (key.thread != job.id || key.run != null && job.runId != null && key.run != job.runId) return key
        val actual = if (key.run == null && job.runId != null) Key(key.thread, job.runId) else key
        if (actual != key) byRun.remove(key)
        if (old != job || actual != key) {
            byRun[actual] = job
            revision++
        }
        return actual
    }

    fun unavailable(key: Key) {
        byRun[key]?.let { observed(key, it.copy(status = "unknown", waiting = false)) }
    }

    fun refresh(rows: List<Job>) {
        rows.forEach { j ->
            val key = Key(j.id, j.runId)
            val former = byRun[key] ?: return@forEach
            if (former.live || former.status == "unknown" || former.waiting) {
                observed(key, former.copy(title = j.title, status = j.status, updatedAt = j.updatedAt,
                    waiting = j.waiting, model = j.model, settled = j.settled))
            }
        }
    }

    val summary: String get() {
        val items = byRun.values
        val running = items.count { it.live && !it.needsAttention && it.status != "queued" }
        val waiting = items.count { it.needsAttention || it.status == "queued" }
        val done = items.count { it.status == "completed" || it.status == "idle" }
        val stopped = items.count { it.status in setOf("interrupted", "cancelled", "rolled_back") }
        val failed = items.count { it.status == "failed" }
        val unknown = items.size - running - waiting - done - stopped - failed
        return buildList {
            if (running > 0) add(if (running == 1) "1 läuft" else "$running laufen")
            if (waiting > 0) add(if (waiting == 1) "1 wartet" else "$waiting warten")
            if (done > 0) add("$done fertig")
            if (stopped > 0) add("$stopped gestoppt")
            if (failed > 0) add("$failed fehlgeschlagen")
            if (unknown > 0) add("$unknown ungeklärt")
        }.joinToString(" · ").ifEmpty { "Noch keine Aufträge" }
    }

    fun spoken(): String = "In diesem Gespräch: " + summary + ". " + entries.take(5)
        .joinToString(". ") { it.title.take(85) + " – " + it.state }

    companion object {
        private val question = Regex("(?:(?:und|bitte|sag mir|zeig mir|hey|okay|ok|kannst du mir sagen) )*" +
            "(?:(?:wie viele|wieviele|welche) (?:meiner |meine |der )?(?:aufträge|auftraege|threads|aufgaben|jobs)" +
            " (?:laufen|laufen noch|sind (?:schon )?(?:fertig|abgeschlossen|erledigt|aktiv|offen)|hast du|bearbeitest du)" +
            "|woran arbeitest du|was läuft|was laeuft|was hast du (?:schon )?(?:erledigt|abgeschlossen))" +
            "(?: (?:hier|noch|jetzt|aktuell|gerade|parallel|heute|in diesem gespräch|für mich|denn|bitte))*")
        fun asksAboutCall(text: String): Boolean {
            val words = text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
            // A thread is a T3 object. A run belongs to this conversation only when scoped.
            if (Regex("\\bthreads?\\b").containsMatchIn(words) &&
                !Regex("\\b(hier|in diesem gespräch)\\b").containsMatchIn(words)) return false
            return question.matches(words)
        }
    }
}

internal val Job.needsAttention get() = waiting || status == "waiting"
