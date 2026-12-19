package dev.t3talk

import dev.t3talk.direct.provisionalCheck

/** Only accepted jobs belong here. The global list can refresh matching runs, never add other work. */
internal class ConversationJobs {
    data class Key(val thread: String, val run: String?)
    private val byRun = linkedMapOf<Key, Job>()
    private val checks = mutableMapOf<Key, VoiceCheck>()
    private val regeneratedThreads = mutableSetOf<String>()
    val entries get() = byRun.values.toList().asReversed()
    val threads: List<Job> get() {
        val grouped = linkedMapOf<String, MutableList<Job>>()
        for (job in entries) {
            grouped.getOrPut(job.id) { mutableListOf() }.add(job)
        }
        return grouped.values.map { runs ->
            // `runs` is newest-first. Prefer attention > active > failed/unknown > newest finished.
            runs.minByOrNull { run ->
                when {
                    run.waiting -> 0
                    run.phase == JobPhase.RUNNING -> 1
                    run.phase == JobPhase.WAITING -> 2
                    run.phase == JobPhase.FAILED || run.phase == JobPhase.UNKNOWN -> 3
                    else -> 4
                }
            } ?: runs.first()
        }
    }
    val size get() = byRun.size
    var revision = 0
        private set

    fun accepted(result: Dispatch, title: String, target: Selection, request: String? = null): Key {
        val thread = requireNotNull(result.id)
        val active = byRun.keys.lastOrNull { it.thread == thread && byRun[it]?.live == true }
        val key = when {
            result.runId == null && active != null -> active
            else -> Key(thread, result.runId)
        }
        val project = result.projectId ?: target.projectId
        val old = byRun[key]
        // The paired service may still return the old, clipped transcript. A
        // pending-question response has no subject and must not rename a task.
        val check = if (old == null && result.subject != null && result.subject != "Zugangsdaten")
            request?.let(::provisionalCheck) else null
        if (check != null && check.name == null) checks[key] = check
        val job = Job(thread, result.title ?: title.takeIf { it.isNotBlank() && it.length <= 60 } ?: "Sprachauftrag", "starting", project, Talk.catalog?.project(project) ?: project,
            target.agent?.display.orEmpty(), result.runId, "", result.text, "", false, emptyList(), null, 0, null,
            subject = check?.title ?: result.subject)
        // A brief confirmation or steering message belongs to the existing task.
        byRun[key] = old?.copy(status = "running", waiting = false, blocked = false,
            subject = old.subject ?: result.subject) ?: job
        revision++
        return key
    }

    /** A continuation or steering request reuses the same run. A new run in the same thread is separate. */
    fun observed(key: Key, job: Job): Key {
        val old = byRun[key] ?: return key
        if (key.thread != job.id || key.run != null && job.runId != null && key.run != job.runId) return key
        val actual = if (key.run == null && job.runId != null) Key(key.thread, job.runId) else key
        if (actual != key) byRun.remove(key)
        val subject = refineHeading(key, actual, job) ?: old.subject ?: job.subject
        val entry = if (subject != job.subject) job.copy(subject = subject) else job
        if (old != entry || actual != key) {
            byRun[actual] = entry
            revision++
        }
        return actual
    }

    private fun refineHeading(key: Key, actual: Key, job: Job): String? {
        val check = checks.remove(key) ?: return null
        // The per-run observers already filter activity by run. A thread-wide
        // snapshot without that identity is never evidence for a new subject.
        if (job.runId != null && job.runId == actual.run) {
            check.clarifiedBy(job.activity)?.let { return it }
        }
        if (job.live) checks[actual] = check
        return null
    }

    fun subjectOf(job: Job): String? = byRun[Key(job.id, job.runId)]?.subject

    fun refineSubject(thread: String, runId: String?, title: String): Boolean {
        val cleaned = title.trim()
        if (cleaned.isEmpty()) return false
        val exactKey = Key(thread, runId)
        val key = when {
            byRun.containsKey(exactKey) -> exactKey
            else -> byRun.keys.lastOrNull { it.thread == thread && (runId == null || it.run == null) }
                ?: return false
        }
        val current = byRun[key] ?: return false
        if (current.subject == "Zugangsdaten" || current.subject == cleaned) return false
        checks.remove(key)
        byRun[key] = current.copy(subject = cleaned)
        revision++
        return true
    }

    fun unavailable(key: Key) {
        byRun[key]?.let { observed(key, it.copy(status = "unknown", waiting = false, blocked = false)) }
    }

    fun missing(rows: List<Job>): List<Key> {
        val visible = rows.mapTo(mutableSetOf()) { Key(it.id, it.runId) }
        return byRun.filter { (key, job) -> job.live && key !in visible }.keys.toList()
    }

    fun markTitleRegenerated(thread: String) {
        if (thread.isNotBlank()) regeneratedThreads.add(thread)
    }

    /** Dashboard metadata may change after a native title job or auto-settle. Status
     * during a call still comes exclusively from its per-run observer. */
    fun refreshTitles(rows: List<Job>) {
        val threads = rows.associateBy { it.id }
        val consumed = mutableSetOf<String>()
        byRun.entries.forEach { entry ->
            val old = entry.value
            val latest = threads[old.id] ?: return@forEach
            val adoptTitle = old.id in regeneratedThreads && old.subject != "Zugangsdaten"
            if (old.title != latest.title || old.settled != latest.settled || (adoptTitle && old.subject != latest.title)) {
                val nextSubject = if (adoptTitle && old.title != latest.title) latest.title else old.subject
                if (adoptTitle && old.title != latest.title) consumed.add(old.id)
                entry.setValue(old.copy(title = latest.title, settled = latest.settled, subject = nextSubject))
                revision++
            }
        }
        regeneratedThreads.removeAll(consumed)
    }

    fun refresh(rows: List<Job>) {
        rows.forEach { j ->
            val key = Key(j.id, j.runId)
            val former = byRun[key] ?: return@forEach
            if (former.live || former.status == "unknown" || former.settled != j.settled || former.title != j.title) {
                if (!former.live && former.status != "unknown" && j.live) {
                    observed(key, former.copy(title = j.title))
                    return@forEach
                }
                observed(key, former.copy(title = j.title, status = j.status, updatedAt = j.updatedAt,
                    waiting = j.waiting, blocked = j.blocked, model = j.model, settled = j.settled))
            }
        }
    }

    val summary: String get() = formatSummary(byRun.values)
    val threadSummary: String get() = formatSummary(threads)

    private fun formatSummary(items: Collection<Job>): String {
        val counts = items.groupingBy { it.phase }.eachCount()
        val running = counts[JobPhase.RUNNING] ?: 0
        val waiting = counts[JobPhase.WAITING] ?: 0
        val done = counts[JobPhase.FINISHED] ?: 0
        val stopped = counts[JobPhase.STOPPED] ?: 0
        val failed = counts[JobPhase.FAILED] ?: 0
        val unknown = counts[JobPhase.UNKNOWN] ?: 0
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
        .joinToString(". ") { it.taskTitle.take(85) + " – " + it.state }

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
