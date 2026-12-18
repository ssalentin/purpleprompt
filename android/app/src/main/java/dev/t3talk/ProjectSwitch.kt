package dev.t3talk

/** Only a standalone command changes the call. A mention inside a task is ordinary speech. */
internal object ProjectSwitch {
    private val punctuation = Regex("[^\\p{L}\\p{N}]+")
    private val destination = "(?:(?:in das|ins|in|zum|zu dem|zu|auf das|auf|nach) (?:projekt )?|projekt )"
    private val command = Regex(
        "(?:(?:okay|ok|und|bitte|jetzt) )*" +
            "(?:(?:wechsle|wechsel|wechsele|geh|gehe|spring)(?: bitte)?(?: jetzt)? $destination(.+?)" +
            "|(?:ich möchte|ich will|lass uns|kannst du|können wir)(?: bitte)?(?: jetzt)? $destination(.+?) wechseln" +
            "|projekt wechseln|(?:wechsle|wechsel|wechsele) (?:bitte )?das projekt)(?: bitte)?"
    )

    private val switchTo = Regex("""\b(?:wechsle|wechsel|wechsele|wechseln)\b""")
    private val technicalTarget = Regex("""^(?:branch|zweig|commit|tag|thread|modell|datei|verzeichnis|ordner|seite|tab)\b""")

    private fun words(text: String) = punctuation.replace(text.lowercase(), " ").trim()
    private fun key(text: String) = words(text).replace(Regex("\\b(?:tee|t) (?:drei|3)\\b"), "t3")
        .replace(" ", "").replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss")

    fun requested(text: String, catalog: Catalog?): String? {
        if (text.length > 200) return null
        val phrase = words(text)
        if (phrase in setOf("ich möchte das projekt wechseln", "ich möchte in ein anderes projekt wechseln",
                "ich will das projekt wechseln", "lass uns das projekt wechseln")) return ""
        val match = command.matchEntire(phrase) ?: return null
        val name = (match.groups[1] ?: match.groups[2])?.value.orEmpty()
        // “Geh auf die Webseite” and “Wechsle zu Branch X” are tasks, too.
        return name.takeIf {
            "projekt" in phrase.split(" ") || catalog != null && matches(name, catalog).isNotEmpty() ||
                switchTo.containsMatchIn(phrase) && !technicalTarget.containsMatchIn(name)
        }
    }

    fun matches(name: String, catalog: Catalog): List<Project> {
        val wanted = key(name)
        if (wanted.isEmpty()) return emptyList()
        return catalog.projects.filter { key(it.title) == wanted || it.free && wanted == "keinprojekt" }
    }
}
