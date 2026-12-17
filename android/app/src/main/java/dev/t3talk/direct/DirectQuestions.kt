package dev.t3talk.direct

import dev.t3talk.Project
import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal fun String.comparableWords(): String = Normalizer.normalize(lowercase(Locale.ROOT)
    .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss"), Normalizer.Form.NFKD)
    .replace(Regex("""\p{M}"""), "").replace(Regex("""[^\p{L}\d]+"""), " ").trim()

internal fun spokenProject(speech: String, projects: List<Project>): Project? {
    val words = speech.comparableWords().split(' ')
    val matches = projects.filterNot { it.free }.mapNotNull { p ->
        val name = p.title.comparableWords().replace(" ", "")
        if (name.length < 2) return@mapNotNull null
        val matched = words.indices.any { start ->
            var found = ""
            for (i in start..words.lastIndex) {
                found += words[i]
                if (found == name) return@any true
                if (!name.startsWith(found)) break
            }
            false
        }
        if (matched) p to name else null
    }
    return matches.filter { (_, key) -> matches.none { (_, k) -> k != key && k.contains(key) } }
        .singleOrNull()?.first
}

internal fun isSideTask(text: String): Boolean {
    val line = text.comparableWords()
    if (Regex("""\b(nicht|kein\w*|ohne|not|don t|no) (noch |einen? )?(separat\w*|nebenbei|eigen\w*|neu\w*|parallel\w*)\b""").containsMatchIn(line)) return false
    return Regex("""\b((neue|separate|eigene|weitere|parallele)[rsnm]? (thread|auftrag|aufgabe|agent|chat)|unabhaengig davon|in einem anderen thread|new thread|separate (task|thread)|as a side task)\b""").containsMatchIn(line) ||
        Regex("""^(?:(?:und|bitte|mach|mache|das|noch|mal|doch|kannst du|starte|pruefe?|recherchiere?|schau|erledige|suche?|frag|lass|auch|dazu|jetzt|please) )*(?:nebenbei|parallel(?: dazu)?|separat|in parallel)\b""").containsMatchIn(line)
}

internal fun taskSubject(message: String, project: String): String {
    val text = message.comparableWords()
    val day = when {
        "uebermorgen" in text -> " für übermorgen"
        "morgen" in text -> " für morgen"
        "heute" in text -> " für heute"
        else -> ""
    }
    return when {
        Regex("""\b(kalender|termine?|meetings?)\b""").containsMatchIn(text) -> when {
            Regex("""\b(absagen|stornieren)\b|\bsag(?:e|st)?\b.*\bab(?: bitte)?$""").containsMatchIn(text) -> "Termin absagen"
            Regex("""\b(verschieb\w*|verleg\w*)\b""").containsMatchIn(text) -> "Termin verschieben"
            else -> "Termine" + day.ifBlank { " im Kalender" }
        }
        Regex("""\b(wetter|regen|temperatur|wettervorhersage)\b""").containsMatchIn(text) -> "Wettervorhersage" + day
        Regex("""\b(tests?|builds?|compile|kompilieren)\b""").containsMatchIn(text) -> "Build und Tests"
        Regex("""\b(mails?|emails?|posteingang)\b""").containsMatchIn(text) -> "Posteingang"
        else -> "Sprachauftrag · " + project
    }
}

internal fun ask(question: JSONObject): String {
    val options = question.rows("options").mapNotNull { it.string("label") }
    return question.string("question").orEmpty() + if (options.isEmpty()) "" else " " + options.joinToString(" oder ") + "?"
}

/** Free-text replies, spoken option numbers and multiple questions in one T3 response. */
internal class DirectQuestions {
    private data class Draft(val id: String, val at: Long, val answers: JSONObject)
    private val drafts = linkedMapOf<String, Draft>()
    private val order = listOf("erste", "zweite", "dritte", "vierte", "fuenfte", "sechste", "siebte", "achte", "neunte", "zehnte")

    private fun choice(q: JSONObject, text: String): String? {
        val phrase = text.comparableWords()
        val options = q.rows("options")
        val n = phrase.replace(Regex("""^(?:(?:ich nehme|nimm|bitte|die|das|option|nummer) )+"""), "")
            .replace(Regex(""" (?:bitte|option|variante|moeglichkeit)$"""), "")
        val option = options.find { it.string("label")?.comparableWords() == phrase || it.string("value")?.comparableWords() == phrase }
            ?: options.getOrNull(n.toIntOrNull()?.takeIf { it in 1..options.size }?.minus(1) ?: order.indexOf(n))
        return option?.string("value") ?: option?.string("label")
    }

    /** Returns the next question, or null once the entire reply has been acknowledged. */
    fun answer(thread: String, request: JSONObject, text: String, send: (JSONObject) -> Unit): String? {
        val now = System.currentTimeMillis()
        drafts.entries.removeAll { now - it.value.at > 30 * 60_000L }
        val id = request.getString("requestId")
        val questions = request.rows("questions")
        val prior = drafts[thread]?.takeIf { it.id == id }?.answers
        val index = prior?.length() ?: 0
        val question = questions.getOrNull(index) ?: return "Öffne die Rückfrage in T3 Code."
        val custom = question.rows("options").isEmpty() || question.optBoolean("allowCustomAnswer", true)
        val match = choice(question, text)
        val value = when {
            question.optBoolean("multiSelect") -> {
                val choices = if (match != null) listOf(match) else text.split(Regex("""\s*(?:[,;]|\s+und\s+|\s+and\s+)\s*""", RegexOption.IGNORE_CASE))
                    .filter(String::isNotBlank).map { choice(question, it) }
                if (choices.any { it == null } && !custom) return ask(question)
                JSONArray(if (choices.any { it == null }) listOf(text) else choices.distinct())
            }
            else -> match ?: if (custom) text else return ask(question)
        }
        val answers = JSONObject(prior?.toString() ?: "{}").put(question.getString("id"), value)
        if (index + 1 < questions.size) {
            drafts[thread] = Draft(id, now, answers)
            return "Frage " + (index + 2) + " von " + questions.size + ". " + ask(questions[index + 1])
        }
        send(obj("threadId" to thread, "requestId" to id, "action" to "respond", "answers" to answers))
        drafts.remove(thread)
        return null
    }
}
