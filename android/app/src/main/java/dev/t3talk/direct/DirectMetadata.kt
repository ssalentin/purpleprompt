package dev.t3talk.direct

import dev.t3talk.Catalog
import dev.t3talk.Project
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

internal class DirectMetadata(
    private val listPage: (JSONObject) -> JSONObject,
) {
    private enum class Topic { THREADS, PROJECTS, MODELS }
    private enum class Filter { LIVE, WAITING, DONE, FAILED, OPEN, SETTLED, ALL }

    private data class Query(
        val topic: Topic,
        val filter: Filter,
        val count: Boolean,
        val project: Project?,
        val children: Boolean,
    )

    private data class Scope(
        val project: Project?,
        val children: Boolean,
    )

    private data class ThreadRow(
        val threadId: String,
        val title: String?,
        val model: String?,
        val status: String,
        val parentThreadId: String?,
        val relationshipToParent: String?,
        val pendingRequestCount: Int,
        val blockedOnThreadWait: Boolean,
    )

    private data class ThreadBatch(
        val threads: List<ThreadRow>,
        val total: Int,
    )

    private val scopes = LinkedHashMap<String, Scope>()

    fun answer(
        session: String,
        message: String,
        catalog: Catalog,
        currentProject: String?,
    ): String? {
        val previous = scopes.remove(session)
        var query = parseQuery(message, catalog.projects, currentProject)
        if (query == null && previous != null && isThreadCountFollowUp(message)) {
            val expanded = parseQuery(expandThreadCount(message), emptyList(), null)
            if (expanded != null) {
                val resolvedProject = previous.project?.let { prev ->
                    catalog.projects.firstOrNull { it.id == prev.id } ?: prev
                }
                query = expanded.copy(
                    project = resolvedProject,
                    children = previous.children,
                    count = !LIST_PRONOUN.containsMatchIn(normalize(message)),
                )
            }
        }
        if (query == null) return null
        val reply = formatAnswer(query, catalog)
        if (query.topic == Topic.THREADS) {
            remember(session, Scope(query.project, query.children))
        }
        return reply
    }

    fun clear(session: String) {
        scopes.remove(session)
    }

    private fun remember(session: String, scope: Scope) {
        scopes.remove(session)
        scopes[session] = scope
        while (scopes.size > MAX_SESSIONS) {
            val oldest = scopes.entries.iterator().next().key
            scopes.remove(oldest)
        }
    }

    private fun parseQuery(
        text: String,
        projects: List<Project>,
        currentProject: String?,
    ): Query? {
        if (text.length > MAX_QUERY_LENGTH || MULTI_SENTENCE_QUESTION.containsMatchIn(text)) return null
        val source = normalize(text)
        // Repair ASR homophones only when the other half of a T3 status question is unambiguous.
        var explicit = T3_BRAND.replace(source, "t3")
        if (T3_WORD.containsMatchIn(explicit)) {
            explicit = ASR_THREAD_HOMOPHONES.replace(explicit, "threads")
        } else if (
            THREAD_LITERAL.containsMatchIn(explicit) &&
            (ACTIVE.containsMatchIn(explicit) || WAITING.containsMatchIn(explicit) || DONE.containsMatchIn(explicit))
        ) {
            explicit = ICODE_IN_T3.replaceFirst(explicit, "in t3")
        }

        // A joined or misheard subject is only unambiguous in the complete T3 status question.
        MISHEARD_STATUS.matchEntire(explicit.replaceFirst(INTRODUCTION, ""))?.let {
            explicit = it.groupValues[1] + " threads laufen in t3"
        }
        val inT3 = T3_WORD.containsMatchIn(explicit)
        val inMcp = inT3 || MCP_WORD.containsMatchIn(explicit)
        val clean = explicit
            .replaceFirst(INTRODUCTION, "")
            .replaceFirst(LEADING_T3, "")
            .replaceFirst(LEADING_QUESTION, "")
            .replaceFirst(TRAILING_AUF, "$1")
        if (clean.isEmpty() || EXTRA_ACTION.containsMatchIn(clean) || FORBIDDEN_DOMAIN.containsMatchIn(clean)) {
            return null
        }
        if (!REQUEST.containsMatchIn(clean) && !TERSE_THREADS.matches(clean)) return null

        val total = COUNT.containsMatchIn(clean)
        val withChildren = CHILD.containsMatchIn(clean)
        val threadTopic = THREADS.containsMatchIn(clean) || withChildren
        var project = projectFromSpeech(text, projects)

        if (!threadTopic &&
            PROJECTS_WORD.containsMatchIn(clean) &&
            !PROJECTS_FORBIDDEN.containsMatchIn(clean) &&
            PROJECTS_REQUEST.containsMatchIn(clean) &&
            (inMcp || PROJECTS_STANDALONE.matches(clean))
        ) {
            return Query(Topic.PROJECTS, Filter.ALL, total, null, false)
        }

        if (!threadTopic &&
            MODELS_WORD.containsMatchIn(clean) &&
            (inT3 || MODELS_AVAILABILITY.containsMatchIn(clean)) &&
            !MODELS_FORBIDDEN.containsMatchIn(clean)
        ) {
            return Query(Topic.MODELS, Filter.ALL, total, null, false)
        }

        val liveWhoWhat = inT3 && ACTIVE.containsMatchIn(clean) &&
            (WAS_WER.containsMatchIn(clean) || WHAT_IS_RUNNING.containsMatchIn(clean))
        if (!threadTopic && !liveWhoWhat) return null
        if (TIME_OR_CALL_SCOPE.containsMatchIn(clean)) return null

        if (project == null && CURRENT_PROJECT_REF.containsMatchIn(clean)) {
            val resolved = currentProject
                ?.takeIf { it.isNotBlank() && it != "auto" }
                ?.let { id -> projects.firstOrNull { it.id == id && !it.free } }
                ?: return null
            if (!inT3 && !withChildren && !STRONG_THREAD_WORD.containsMatchIn(clean)) return null
            project = resolved
        }

        if (!inT3 && project == null && !withChildren && !STRONG_THREAD_WORD.containsMatchIn(clean)) return null
        if (!inT3 && project == null) {
            val withoutStatusPreps = STATUS_PREPOSITION.replace(clean, " ")
            if (PREPOSITION.containsMatchIn(withoutStatusPreps)) return null
        }

        val filter = when {
            SETTLED.containsMatchIn(clean) -> Filter.SETTLED
            FAILED.containsMatchIn(clean) -> Filter.FAILED
            ACTIVE.containsMatchIn(clean) && WAITING.containsMatchIn(clean) -> Filter.LIVE
            WAITING.containsMatchIn(clean) -> Filter.WAITING
            DONE.containsMatchIn(clean) -> Filter.DONE
            ACTIVE.containsMatchIn(clean) || NOW_OR_STATUS.containsMatchIn(clean) -> Filter.LIVE
            OPEN.containsMatchIn(clean) -> Filter.OPEN
            else -> Filter.ALL
        }
        if (filter == Filter.ALL && !inT3 && project == null && !withChildren && !THREAD_LITERAL.containsMatchIn(clean)) {
            return null
        }
        if (filter == Filter.ALL && !total && !ALL_LIST_HINT.containsMatchIn(clean)) {
            return null
        }
        return Query(Topic.THREADS, filter, total, project, withChildren)
    }

    private fun isThreadCountFollowUp(text: String): Boolean {
        if (text.length > MAX_FOLLOW_UP_LENGTH || MULTI_SENTENCE_QUESTION.containsMatchIn(text)) return false
        val core = normalize(text).replaceFirst(INTRODUCTION, "")
        return FOLLOW_UP.matches(core)
    }

    private fun expandThreadCount(text: String): String =
        "Wie viele Threads " + normalize(text).replaceFirst(INTRODUCTION, "")

    private fun formatAnswer(query: Query, catalog: Catalog): String {
        if (query.topic != Topic.THREADS) {
            val labels = if (query.topic == Topic.PROJECTS) {
                catalog.projects.map { it.title }
            } else {
                catalog.models.map { it.label.ifBlank { it.model } }
            }
            val singular = if (query.topic == Topic.PROJECTS) "Projekt" else "Modell"
            val plural = if (query.topic == Topic.PROJECTS) "Projekte" else "Modelle"
            val head = if (labels.size == 1) {
                "In T3 ist 1 $singular verfügbar."
            } else {
                "In T3 sind ${labels.size} $plural verfügbar."
            }
            val list = if (query.count || labels.isEmpty()) "" else " " + labels.joinToString(", ").take(1250)
            return head + list
        }

        val where = query.project?.let { "In ${it.title}" } ?: "In T3"
        val live = query.filter == Filter.LIVE || query.filter == Filter.WAITING
        val batch = collectThreads(query, live)
        val subs = batch.threads.filter(::isChild)
        val selected = if (query.children) subs else batch.threads.filterNot(::isChild)
        val noun = if (query.children) "Unteragent" else "Hauptthread"
        val plural = if (query.children) "Unteragenten" else "Hauptthreads"

        if (!live) {
            val n = if (query.children) selected.size else batch.total
            val label = when (query.filter) {
                Filter.DONE -> "abgeschlossen"
                Filter.FAILED -> "fehlgeschlagen"
                Filter.OPEN -> "offen"
                Filter.SETTLED -> "abgelegt"
                else -> "vorhanden"
            }
            val head = if (n == 1) "$where ist 1 $noun $label." else "$where sind $n $plural $label."
            return head + if (query.count) "" else formatNames(selected)
        }

        val running = selected.filterNot(::waits)
        val waiting = selected.filter(::waits)
        if (query.filter == Filter.WAITING) {
            val head = if (waiting.size == 1) {
                "$where wartet 1 $noun auf Eingabe oder Ausführung."
            } else {
                "$where warten ${waiting.size} $plural auf Eingabe oder Ausführung."
            }
            return head + if (query.count) "" else formatNames(waiting)
        }

        val main = if (running.size == 1) {
            "$where läuft 1 $noun."
        } else {
            "$where laufen ${running.size} $plural."
        }
        val more = if (waiting.isNotEmpty()) {
            " ${waiting.size}" + if (waiting.size == 1) " wartet." else " warten."
        } else {
            ""
        }
        val busySubs = subs.count { !waits(it) }
        val waitingSubs = subs.size - busySubs
        val related = if (query.children || subs.isEmpty()) {
            ""
        } else {
            val activeSubsText = if (busySubs == 1) {
                " Separat ist 1 Unteragent aktiv."
            } else {
                " Separat sind $busySubs Unteragenten aktiv."
            }
            val waitingSubsText = if (waitingSubs > 0) {
                " $waitingSubs" + if (waitingSubs == 1) " Unteragent wartet." else " Unteragenten warten."
            } else {
                ""
            }
            activeSubsText + waitingSubsText
        }
        return main + more + related + if (query.count) "" else formatNames(running)
    }

    private fun collectThreads(query: Query, live: Boolean): ThreadBatch {
        val exhaust = live || query.children
        val first = listPage(pageArgs(query, live, cursor = 0))
        val firstRows = parseThreads(first)
        val total = if (first.has("total") && !first.isNull("total")) {
            first.optInt("total", firstRows.size)
        } else {
            firstRows.size
        }
        val rows = LinkedHashMap<String, ThreadRow>()
        for (row in firstRows) rows[row.threadId] = row

        var cursor = 0
        var page = first
        var pages = 1
        while (exhaust && pages < MAX_PAGES) {
            val next = nextCursor(page) ?: break
            if (next <= cursor) break
            cursor = next
            page = listPage(pageArgs(query, live, cursor))
            for (row in parseThreads(page)) rows[row.threadId] = row
            pages++
        }
        return ThreadBatch(rows.values.toList(), total)
    }

    private fun pageArgs(query: Query, live: Boolean, cursor: Int): JSONObject =
        JSONObject().apply {
            if (query.project != null) {
                put("projectId", query.project.id)
                put("allProjects", false)
            } else {
                put("allProjects", true)
            }
            when (query.filter) {
                Filter.LIVE, Filter.WAITING -> put("statuses", JSONArray().apply { LIVE_STATUSES.forEach(::put) })
                Filter.DONE -> put("statuses", JSONArray().put("completed"))
                Filter.FAILED -> put("statuses", JSONArray().put("failed"))
                Filter.OPEN -> put("settled", false)
                Filter.SETTLED -> put("settled", true)
                Filter.ALL -> Unit
            }
            put("cursor", cursor)
            put("includeSubagents", live || query.children)
            put("limit", PAGE_LIMIT)
        }

    private fun parseThreads(page: JSONObject): List<ThreadRow> {
        val array = page.optJSONArray("threads") ?: return emptyList()
        val result = ArrayList<ThreadRow>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.str("threadId") ?: item.str("id") ?: continue
            result.add(
                ThreadRow(
                    threadId = id,
                    title = item.str("title"),
                    model = item.str("model"),
                    status = item.str("status").orEmpty(),
                    parentThreadId = item.str("parentThreadId"),
                    relationshipToParent = item.str("relationshipToParent"),
                    pendingRequestCount = item.optInt("pendingRequestCount", 0),
                    blockedOnThreadWait = item.optBoolean("blockedOnThreadWait", false),
                )
            )
        }
        return result
    }

    private fun nextCursor(page: JSONObject): Int? {
        val raw = page.opt("nextCursor") ?: return null
        if (raw === JSONObject.NULL) return null
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.toIntOrNull()
            else -> null
        }
    }

    private fun isChild(row: ThreadRow): Boolean =
        row.relationshipToParent == "subagent" ||
            (row.parentThreadId != null && row.relationshipToParent == null)

    private fun waits(row: ThreadRow): Boolean =
        row.status == "waiting" ||
            row.status == "queued" ||
            row.pendingRequestCount > 0 ||
            row.blockedOnThreadWait

    private fun formatNames(rows: List<ThreadRow>): String {
        if (rows.isEmpty()) return ""
        val joined = rows.take(5).joinToString(". ") { row ->
            val title = (row.title ?: "Thread").take(95)
            if (row.model != null) "$title mit ${row.model}" else title
        }
        return " $joined" + if (rows.size > 5) ". Und weitere." else "."
    }

    private fun projectFromSpeech(text: String, projects: List<Project>): Project? {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return null
        val spoken = " $normalized "
        val tokens = normalized.split(" ")

        fun joined(term: String): Boolean {
            for (i in tokens.indices) {
                val candidate = StringBuilder()
                var j = i
                while (j < tokens.size && candidate.length < term.length) {
                    candidate.append(tokens[j])
                    val current = candidate.toString()
                    if (current == term) return true
                    if (!term.startsWith(current)) break
                    j++
                }
            }
            return false
        }

        var best: Project? = null
        var score = 0
        var ambiguous = false
        for (project in projects) {
            val name = normalize(project.title)
            val compact = name.replace(" ", "")
            if (name.isEmpty() || name == "no project") continue
            var s = when {
                spoken.contains(" $name ") -> 200 + name.length
                compact.length >= 4 && joined(compact) -> 180 + compact.length
                else -> 0
            }
            for (part in words(name)) {
                if (part.length >= 4 && part !in ORDINARY_WORDS && spoken.contains(" $part ")) {
                    s += part.length
                }
            }
            if (s > score) {
                best = project
                score = s
                ambiguous = false
            } else if (s > 0 && s == score) {
                ambiguous = true
            }
        }
        return if (ambiguous) null else best
    }

    private fun words(text: String): List<String> =
        normalize(text).split(" ").filter { it.length >= 3 }

    private fun normalize(text: String): String {
        val composed = Normalizer.normalize(text, Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)
            .replace("ä", "ae")
            .replace("ö", "oe")
            .replace("ü", "ue")
            .replace("ß", "ss")
        val decomposed = Normalizer.normalize(composed, Normalizer.Form.NFKD)
        val withoutMarks = COMBINING_MARKS.replace(decomposed, "")
        return NON_ALNUM.replace(withoutMarks, " ").trim()
    }

    private fun JSONObject.str(key: String): String? =
        (opt(key) as? String)?.takeIf(String::isNotBlank)

    private companion object {
        const val MAX_QUERY_LENGTH = 360
        const val MAX_FOLLOW_UP_LENGTH = 110
        const val MAX_SESSIONS = 64
        const val MAX_PAGES = 100
        const val PAGE_LIMIT = 100

        val LIVE_STATUSES = listOf("preparing", "queued", "starting", "running", "waiting")

        val COMBINING_MARKS = Regex("""\p{M}+""")
        val NON_ALNUM = Regex("""[^\p{L}0-9]+""")
        val MULTI_SENTENCE_QUESTION = Regex("""\?\s+\p{L}""")

        val ACTIVE = Regex(
            """\b(?:laeuf\w*|lauf\w*|arbeiten|arbeitend\w*|aktiv\w*|running|active|in arbeit|in bearbeitung)\b"""
        )
        val DONE = Regex(
            """\b(?:fertig\w*|erledigt\w*|abgeschlossen\w*|beendet\w*|completed|done|finished)\b"""
        )
        val WAITING = Regex(
            """\b(?:wart\w*|rueckfragen?|freigaben?|pending|waiting|queued|warteschlange)\b"""
        )
        val CHILD = Regex("""\b(?:unteragenten?|sub ?agents?|subagenten?)\b""")
        val THREADS = Regex(
            """\b(?:threads?|threats?|treads?|freds?|chats?|laeufe|auftraege|aufgaben|jobs?|agenten?|tasks?|agents?)\b"""
        )
        val T3_BRAND = Regex("""\b(?:t|tee|ti|tier) ?(?:3|drei|three)(?: ?(?:code|kode))?\b""")
        val T3_WORD = Regex("""\bt3\b""")
        val MCP_WORD = Regex("""\bmcp\b""")
        val MISHEARD_STATUS = Regex("""(wie ?viele|welche) (?:threads?|threats?|treads?|threds?|treds?|triads?|triaths?|triathlons?) ?laufen (?:jetzt |gerade |grade |aktuell )*in t3""")
        val ASR_THREAD_HOMOPHONES = Regex(
            """\b(?:triads?|trets?|treds?|threds?|threats?|freads?|frets?|thrads?)\b"""
        )
        val THREAD_LITERAL = Regex("""\bthreads?\b""")
        val ICODE_IN_T3 = Regex("""\b(?:in|bei|auf) (?:dem |den )?i ?code\b""")
        val COUNT = Regex("""\b(?:wie ?viel(?:e|en)?|anzahl|zaehle|how many|number of|count)\b""")
        val INTRODUCTION = Regex(
            """^(?:(?:aehm?|mhm+|hm+|ach|so|ja|genau|dann|und|du|okay|ok|also|gut|bitte|mal|kurz|hey|hallo|noch|eben|mir|einmal|denn|kannst du|koenntest du|wuerdest du|magst du|sag|sage|sagen|zeig|zeige|zeigen|nenn|nenne|nennen|gib|gibst du|guck|schau|schaue|sieh|nach|pruef|pruefe|verrate|please|can you|tell me|show me) )*"""
        )
        val LEADING_T3 = Regex("""^(?:in |bei |auf )?t3 (?:bitte )?""")
        val LEADING_QUESTION = Regex("""^(?:nach |einmal )?(?:ob |denn )?(?=wie |welche |was )""")
        val TRAILING_AUF = Regex("""^(liste .+) auf$""")
        val REQUEST = Regex(
            """^(?:wie ?viel\w*|welche\w*|wie steht es um|wie ist (?:der )?status|wie sieht es|was|wer|sind|laufen|warten|hat|hast du|bekommst du|kriegst du|siehst du|gibt es|liste|alle|eine liste|die (?:anzahl|projektliste|projektuebersicht)|projektliste|projektuebersicht|anzahl|zaehle|status|uebersicht|einen? ueberblick|eine uebersicht|list|how many|what|which|are|count|number of)\b"""
        )
        val TERSE_THREADS = Regex("""^(?:aktive|laufende|wartende|offene|abgeschlossene) (?:t3 )?threads?$""")
        val EXTRA_ACTION = Regex(
            """\b(?:und dann|und (?:bitte|starte|oeffne|stoppe|beende|lege|setze|analysiere|schicke?|sende|erstelle|fasse|recherchiere|aendere|such\w*|schreib\w*|bearbeite|sag\w*|erklaere?|zeige?|mach\w*|pruefe?)|anschliessend|ausserdem|danach|loesche?|schliesse?|abbrechen|starte\w*|stoppen|beenden|erstellen|erzeugen|schreiben|loeschen|aendern|senden|zusammenfassen|and then|then|delete|create|start|stop|cancel|send|change|update|build|fix|fork)\b"""
        )
        val FORBIDDEN_DOMAIN = Regex(
            """\b(?:prozessor|cpu|prozess|linux|python|java|kubernetes|docker|discord|instagram|reddit|slack|twitter|email|gmail|social media|entwickeln|bauen|erstellung|verarbeiten|empfehlen)\b"""
        )
        val PROJECTS_WORD = Regex("""\b(?:projekte\w*|projekt(?:liste|uebersicht|namen)|projects?)\b""")
        val PROJECTS_FORBIDDEN = Regex(
            """\b(?:laufen|stand|darin|inhalt|gearbeitet|git|codebasis|dateien|technologien|verwend\w*|nutzen|erledigen)\b"""
        )
        val PROJECTS_REQUEST = Regex(
            """^(?:wie ?viele?|welche|was fuer|liste|alle|die (?:anzahl|projektliste|projektuebersicht)|projektliste|projektuebersicht|anzahl|hast du|bekommst du|kriegst du|siehst du|how many|list|what|which|gibt es|eine liste|eine uebersicht|einen ueberblick)\b"""
        )
        val PROJECTS_STANDALONE = Regex(
            """^(?:(?:wie ?viele?|welche|was fuer|liste|alle|gibt es|hast du|bekommst du|kriegst du|siehst du|what|which|list|how many) )?(?:(?:meine|alle|eine|die|der|my|the|available|verfuegbaren|hinterlegten|bekannten|aktiven|vorhandenen) )*(?:projekte|projektliste|projektuebersicht|projektnamen|projects?)(?: (?:gibt es|habe ich|hast du|siehst du|kennst du|kannst du sehen|stehen zur auswahl|zur auswahl|zur verfuegung|hier|insgesamt|aktuell|gerade|denn|mal|sind|da|verfuegbar|eingerichtet|angelegt|registriert|auf|bitte|do i have|are available|available|please))*$"""
        )
        val MODELS_WORD = Regex("""\b(?:modelle|models)\b""")
        val MODELS_AVAILABILITY = Regex("""\b(?:zur verfuegung|auswaehlen|verfuegbar|installiert|nutzbar)\b""")
        val MODELS_FORBIDDEN = Regex("""\b(?:kosten|vergleich|besser|warum|gut|fuer mich|trainiert)\b""")
        val WAS_WER = Regex("""\b(?:was|wer)\b""")
        val WHAT_IS_RUNNING = Regex("""^what (?:is|s) (?:currently |now |still )?(?:running|active)\b""")
        val TIME_OR_CALL_SCOPE = Regex(
            """\b(?:in diesem gespraech|in dieser unterhaltung|in diesem anruf|heute|gestern|seit|diese woche|letzte woche|letzten [0-9]+ (?:tagen|stunden))\b"""
        )
        val CURRENT_PROJECT_REF = Regex(
            """\b(?:in diesem|im aktuellen|im ausgewaehlten|im gewaehlten|hier im) projekt\b|\bin (?:this|the current) project\b"""
        )
        val STRONG_THREAD_WORD = Regex("""\b(?:threads?|treads?|threats?|freds?|chats?|agenten?|auftraege|jobs)\b""")
        val PREPOSITION = Regex("""\b(?:im|in|bei|auf|fuer)\b""")
        val STATUS_PREPOSITION = Regex(
            """\b(?:in (?:arbeit|bearbeitung|der warteschlange)|im moment|im hintergrund|auf eingabe|auf mich|auf eine freigabe)\b"""
        )
        val SETTLED = Regex("""\b(?:settled|abgelegt\w*)\b""")
        val FAILED = Regex("""\b(?:fehlgeschlagen\w*|fehlerhaft\w*|failed)\b""")
        val NOW_OR_STATUS = Regex("""\b(?:gerade|momentan|status|derzeit)\b""")
        val OPEN = Regex("""\b(?:offen\w*|unsettled)\b""")
        val ALL_LIST_HINT = Regex("""\b(?:liste|alle|gibt es|anzahl|list|welche threads (?:gibt|habe|hast))\b""")
        val FOLLOW_UP = Regex(
            """^(?:(?:wie ?viele?|welche|how many|which) )?(?:(?:davon|sind|sind es|gerade|jetzt|aktuell|momentan|noch|denn|auch|im moment|are|of those) )*(?:aktiv\w*|laufen\w*|laeuf\w*|wart\w*|offen\w*|abgeschlossen\w*|erledigt\w*|fertig\w*|fehlgeschlagen\w*|abgelegt\w*|active|running|done|waiting|completed|finished|failed|settled)(?: (?:sind|davon|es|gerade|noch|jetzt|bitte))*$"""
        )
        val LIST_PRONOUN = Regex("""\b(?:welche|which)\b""")

        val ORDINARY_WORDS = setOf(
            "der", "die", "das", "den", "dem", "ein", "eine", "einen", "einer", "von", "zum", "und", "mit",
            "auf", "nach", "bei", "fuer", "aus", "bitte", "ist", "sind", "was", "wie", "kann", "kannst",
            "aktuelle", "neuen", "thread", "projekt", "habe", "ueber",
        )
    }
}
