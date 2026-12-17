package dev.t3talk

/** Describes work independently of the microphone and the audio coming from the speaker. */
internal data class WorkStatus(
    val title: String, val action: String, val actor: String,
    val tone: Tone, val more: Int = 0, val note: String? = null,
) {
    enum class Tone { WORKING, ATTENTION, QUEUED, DONE, PROBLEM, INACTIVE }

    companion object {
        private fun priority(job: Job) = when {
            job.waiting -> 0
            job.phase == JobPhase.RUNNING -> 1
            job.phase == JobPhase.WAITING -> 2
            job.phase == JobPhase.FAILED || job.phase == JobPhase.UNKNOWN -> 3
            else -> 4
        }

        /** Never rotate the visible row on a timer. An unanswered question stays on top. */
        fun current(jobs: List<Job>, sending: Boolean, catalog: Catalog?): WorkStatus? {
            val focus = jobs.minByOrNull(::priority)
            val live = jobs.count(Job::live)
            if (sending && focus?.waiting != true) return WorkStatus(
                "Übergabe an T3", "Auftrag wird übermittelt", "", Tone.WORKING, live)
            return focus?.let { of(it, catalog).copy(more = (live - 1).coerceAtLeast(0)) }
        }

        fun of(job: Job, catalog: Catalog?): WorkStatus {
            val event = job.activity.lastOrNull()
            val tone = when {
                job.phase == JobPhase.FAILED -> Tone.PROBLEM
                job.phase == JobPhase.STOPPED -> Tone.INACTIVE
                job.waiting -> Tone.ATTENTION
                job.phase == JobPhase.WAITING -> Tone.QUEUED
                job.phase == JobPhase.RUNNING -> Tone.WORKING
                job.phase == JobPhase.FINISHED -> Tone.DONE
                else -> Tone.INACTIVE
            }
            val action = when {
                job.waiting -> if (job.question.isNullOrBlank()) "Freigabe nötig" else "Rückfrage an dich"
                job.phase != JobPhase.RUNNING -> job.state
                job.status == "starting" || job.status == "preparing" -> "Startet"
                job.children > 0 && event?.status != "running" ->
                    if (job.children == 1) "1 Unterauftrag aktiv" else job.children.toString() + " Unteraufträge aktiv"
                else -> step(event)
            }
            val title = job.subject?.takeIf { it.isNotBlank() } ?: job.title.removePrefix("T3 Talk · ")
                .ifBlank { job.project }
            val actor = catalog?.models?.firstOrNull { it.model == job.model }?.label ?: job.model
                .replace(Regex("""-(?:xhigh|high|medium|low|minimal)$"""), "")
                .replace(Regex("""^gpt-([\d.]+)-?"""), "GPT-$1 ")
                .replace(Regex("""^gemini-\d+(?:\.\d+)?-"""), "Gemini ")
                .trim().split(' ').joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
            val note = when {
                job.waiting -> job.question
                job.live && event?.kind in setOf("assistant_message", "agent_message") -> event?.text
                else -> null
            }
            return WorkStatus(title, action, actor, tone, note = note)
        }

        // MCP can contain shell commands, arguments and raw English tool names. Show
        // only the type of operation in a glanceable surface, never a command payload.
        private fun step(event: ActivityLine?): String {
            if (event == null) return "In Arbeit"
            val running = event.status in setOf("starting", "running", "in_progress", "streaming")
            val done = event.status == "completed"
            if (event.kind in setOf("assistant_message", "agent_message")) {
                if (running) return "Formuliert Antwort"
                val phrase = event.text.trim().substringBefore(". ").removeSuffix(".")
                if (phrase.length in 3..31 && phrase.none { it in "\n#*_<>/[]{}@§" }) return phrase
                return "Zwischenstand da"
            }
            if (!running && !done) return "In Arbeit"
            return when (event.kind) {
                "file_edit", "file_change" -> if (running) "Ändert Dateien" else "Dateien geändert"
                "file_read" -> if (running) "Liest Dateien" else "Dateien gelesen"
                "web_search", "web_search_call" -> if (running) "Durchsucht das Web" else "Suche beendet"
                "command_execution" -> if (running) "Führt Befehl aus" else "Befehl ausgeführt"
                "browser_action" -> if (running) "Prüft eine Webseite" else "Webseite geprüft"
                "delegated_task", "subagent_task", "subagent" -> if (running) "Delegiert Aufgabe" else "Unterauftrag beendet"
                "plan" -> if (running) "Erstellt einen Plan" else "Plan erstellt"
                "compaction" -> if (running) "Verdichtet Kontext" else "Kontext verdichtet"
                "image_generation" -> if (running) "Erstellt ein Bild" else "Bild erstellt"
                "dynamic_tool", "tool_call", "custom_tool_call", "mcp_tool", "mcp_tool_call" ->
                    if (running) "Nutzt Werkzeug" else "Werkzeug ausgeführt"
                else -> "In Arbeit"
            }
        }
    }
}
