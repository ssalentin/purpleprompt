package dev.t3talk

import java.text.Normalizer
import java.util.Locale

/** Only a standalone command changes the call. A mention inside a task is ordinary speech. */
internal object ProjectSwitch {
    private val punctuation = Regex("[^\\p{L}\\p{N}]+")
    private val combiningMarks = Regex("\\p{M}+")
    private val multiSentenceQuestion = Regex("\\?\\s+\\p{L}")
    private val destination = "(?:(?:in das|ins|in|zum|zu dem|zu|auf das|auf|nach) (?:(?:das|dem|den|die|der) )?(?:projekt |project )?|(?:projekt|project) )"
    private val command = Regex(
        "(?:(?:hallo|hey|hi|ja|so|gut|okay|ok|und|also|ähm?|bitte|jetzt|dann) )*" +
            "(?:(?:wechsle|wechsel|wechsele|switch(?:e)?|umswitchen|geh|gehe|gehen|spring|schalt(?:e)?)(?: (?:bitte|mal|doch|jetzt|ich|du|wir|uns|bitte mal))* $destination(.+?)(?: (?:um|rüber|zurück|bitte|jetzt))*" +
            "|(?:switch|change|go)(?: please)? (?:to|into) (?:the )?(?:project )?(no project|kein projekt|.+?)(?: project)?(?: please)?" +
            "|(?:ich möchte|ich will|lass uns|kannst du|könntest du|können wir|würdest du)(?: (?:bitte|mal|doch|jetzt|uns|mir))* $destination(.+?) (?:wechseln|umwechseln|umschalten|switchen|umswitchen|gehen|springen)(?: bitte)?" +
            "|projekt wechseln|(?:wechsle|wechsel|wechsele|switch(?:e)?) (?:bitte |mal )?(?:das )?projekt)(?: bitte)?"
    )
    private val genericSwitch = setOf(
        "ich möchte das projekt wechseln",
        "ich möchte in ein anderes projekt wechseln",
        "ich will das projekt wechseln",
        "ich will in ein anderes projekt wechseln",
        "lass uns das projekt wechseln",
        "lass uns in ein anderes projekt wechseln",
        "kannst du das projekt wechseln",
        "kannst du bitte das projekt wechseln",
        "kannst du mal das projekt wechseln",
        "projekt wechseln",
        "wechsle das projekt",
        "wechsel das projekt",
        "wechsele das projekt",
        "switche das projekt",
    )

    private val cancelNoise = Regex("""^(?:(?:okay|ok|bitte|ja|nein|ach) )+""")
    private val cancelTrailing = Regex("""(?: (?:okay|ok|bitte|ja|nein))+$""")
    private val cancelPhrases = setOf(
        "abbrechen", "abbruch", "egal", "lass mal", "lass gut sein",
        "bleib hier", "bleiben wir hier", "doch nicht", "vergiss es",
        "kein wechsel", "nicht wechseln", "cancel", "never mind", "nevermind", "stay here",
    )

    private val listIntro = Regex(
        """^(?:(?:aehm?|mhm+|hm+|ach|so|ja|genau|dann|und|du|okay|ok|also|gut|bitte|mal|kurz|hey|hallo|hi|noch|eben|mir|einmal|denn|kannst du|koenntest du|wuerdest du|magst du|sag|sage|sagen|zeig|zeige|zeigen|nenn|nenne|nennen|gib|guck|schau|schaue|sieh|nach|please|can you|tell me|show me) )*"""
    )
    private val listForbidden = Regex(
        """\b(?:laufen|stand|darin|inhalt|gearbeitet|git|codebasis|dateien|technologien|verwend\w*|nutzen|erledigen|react|threads?|auftraege|aufgaben|tasks?|starte\w*|stopp\w*|beende\w*|oeffne\w*|schreib\w*|aender\w*|loesch\w*|erstell\w*|such\w*|und dann|danach|ausserdem|bei (?:icode|github|gitlab|jira|linear))\b"""
    )
    private val listPattern = Regex(
        """^(?:(?:wie ?viele?|welche|was fuer|liste|alle|gibt es|hast du|bekommst du|kriegst du|siehst du|list|what|which|how many|show|do i have) )?(?:(?:meine|alle|eine|die|der|my|the|available|verfuegbaren|hinterlegten|bekannten|aktiven|vorhandenen) )*(?:projekte|projektliste|projektuebersicht|projektnamen|projects?)(?: (?:gibt es|habe ich|hast du|siehst du|kennst du|kannst du sehen|stehen zur auswahl|zur auswahl|zur verfuegung|hier|insgesamt|aktuell|gerade|denn|mal|sind|da|verfuegbar|eingerichtet|angelegt|registriert|lieferst du|liefert(?: (?:der|das))? mcp|in t3(?: code)?|bei t3(?: code)?|vom mcp|aus mcp|auf|bitte|please|do i have|are available|available|in t3|from mcp))*$"""
    )

    private val switchTo = Regex("""\b(?:wechsle|wechsel|wechsele|wechseln|switch(?:e|en)?|umswitchen|umschalten|schalt(?:e)?)\b""")
    private val technicalTarget = Regex("""^(?:branch|zweig|commit|tag|thread|modell|datei|verzeichnis|ordner|seite|tab|webseite|website|url|link)\b""")
    private val leadingNoise = Regex("""^(?:in das|ins|in|zum|zu dem|zu|auf das|auf|nach|der|die|das|dem|den|the|projekt|project)\s+""")
    private val trailingNoiseKeepFree = Regex("""\s+(?:um|rüber|zurück|bitte|jetzt|please)$""")
    private val trailingNoise = Regex("""\s+(?:projekt|project|um|rüber|zurück|bitte|jetzt|please)$""")

    private fun words(text: String) = punctuation.replace(text.lowercase(Locale.ROOT), " ").trim()
    private fun normalized(text: String): String {
        val composed = Normalizer.normalize(text, Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)
            .replace("ä", "ae")
            .replace("ö", "oe")
            .replace("ü", "ue")
            .replace("ß", "ss")
        return punctuation.replace(combiningMarks.replace(Normalizer.normalize(composed, Normalizer.Form.NFKD), ""), " ").trim()
    }
    private fun key(text: String) = words(text).replace(Regex("\\b(?:tee|t) (?:drei|3)\\b"), "t3")
        .replace(" ", "").replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss")

    private fun cleanName(raw: String): String {
        var value = words(raw)
        while (true) {
            val next = value.replaceFirst(leadingNoise, "").replaceFirst(trailingNoiseKeepFree, "").trim()
            if (next == value) break
            value = next
        }
        val compact = key(value)
        if (compact == "noproject" || compact == "keinprojekt") return value
        while (true) {
            val next = value.replaceFirst(trailingNoise, "").trim()
            if (next == value) break
            value = next
        }
        if (value.endsWith("projekt") && value.length >= 10 && !value.endsWith(" projekt")) {
            value = value.removeSuffix("projekt")
        } else if (value.endsWith("project") && value.length >= 10 && !value.endsWith(" project")) {
            value = value.removeSuffix("project")
        }
        return if (value == "projekt" || value == "project") "" else value
    }

    fun cancelsSwitch(text: String): Boolean {
        if (text.length > 80) return false
        val phrase = words(text).replaceFirst(cancelNoise, "").replaceFirst(cancelTrailing, "").trim()
        return phrase in cancelPhrases
    }

    fun asksForProjectList(text: String): Boolean {
        if (text.length > 180 || multiSentenceQuestion.containsMatchIn(text)) return false
        val clean = normalized(text).replaceFirst(listIntro, "").trim()
        if (clean.isEmpty() || listForbidden.containsMatchIn(clean)) return false
        if (!clean.contains("projekt") && !clean.contains("project")) return false
        return listPattern.matches(clean)
    }

    fun requested(text: String, catalog: Catalog?): String? {
        if (text.length > 200) return null
        val phrase = words(text)
        if (phrase in genericSwitch) return ""
        val match = command.matchEntire(phrase) ?: return null
        val raw = (match.groups[1] ?: match.groups[2] ?: match.groups[3])?.value.orEmpty()
        val name = cleanName(raw)
        if (name.isEmpty()) return ""
        val tokens = phrase.split(" ")
        // “Geh auf die Webseite” and “Wechsle zu Branch X” are tasks, too.
        return name.takeIf {
            "projekt" in tokens || "project" in tokens || catalog != null && matches(name, catalog).isNotEmpty() ||
                switchTo.containsMatchIn(phrase) && !technicalTarget.containsMatchIn(name)
        }
    }

    private data class Candidate(val project: Project, val dist: Int)

    fun matches(name: String, catalog: Catalog): List<Project> {
        val wanted = key(cleanName(name))
        if (wanted.isEmpty()) return emptyList()
        val exact = catalog.projects.filter { key(it.title) == wanted || it.free && wanted in setOf("keinprojekt", "noproject") }
        if (exact.isNotEmpty()) return exact
        if (wanted.length < 5) return emptyList()

        val qualified = catalog.projects.filter { !it.free }.mapNotNull { project ->
            val cand = key(project.title)
            if (cand.length < 4) return@mapNotNull null
            val dist = editDistance(wanted, cand)
            val maxLen = maxOf(wanted.length, cand.length)
            val similarity = 1.0 - dist.toDouble() / maxLen
            val sharedPrefix = wanted.commonPrefixWith(cand).length
            val ok = similarity >= 0.72 || (sharedPrefix >= 7 && similarity >= 0.65)
            if (ok) Candidate(project, dist) else null
        }
        if (qualified.isNotEmpty()) {
            val bestDist = qualified.minOf { it.dist }
            return qualified.filter { it.dist <= bestDist + 1 }.map { it.project }
        }
        if (wanted.length >= 6) {
            return catalog.projects.filter { !it.free && key(it.title).contains(wanted) }
        }
        return emptyList()
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                curr[j + 1] = minOf(
                    curr[j] + 1,
                    prev[j + 1] + 1,
                    prev[j] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }
}
