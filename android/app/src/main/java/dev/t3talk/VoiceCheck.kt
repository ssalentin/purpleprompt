package dev.t3talk

/** Only the subject and action from a disrupted status question are needed
 * to recognise its restatement. Do not retain a second copy of the dictation. */
internal data class VoiceCheck(val noun: String, val verb: String?, val english: Boolean, val name: String?) {
    val title get() = name?.let { "$it · " }.orEmpty() + if (english) "Check $noun" else "$noun prüfen"

    fun clarifiedBy(activity: List<ActivityLine>): String? {
        for (line in activity) {
            if (line.kind != "assistant_message" || line.status != "completed") continue
            val text = line.text.take(280).replace("**", "").trim()
            val question = if (english) englishQuestion(text) else germanQuestion(text)
            if (question != null && question.length <= 64) return question
        }
        return null
    }

    // Match just the indirect question in a plan such as "Ich prüfe, ob der
    // PDF-Bericht bereits erstellt wurde". Never lift a whole sentence into
    // the notification. Only a short qualifier may be added to the same noun.
    private fun germanQuestion(text: String): String? {
        val (article, topic, whenPart, action, auxiliary) = german.find(text)?.destructured ?: return null
        if (!matchesTopic(topic) || action != verb && !(action == "abgebucht" && verb == "gebucht")) return null
        return auxiliary.replaceFirstChar(Char::uppercaseChar) + " $article $topic $whenPart$action?"
    }

    private fun englishQuestion(text: String): String? {
        val (topic, auxiliary, action) = englishPlan.find(text)?.destructured ?: return null
        if (!matchesTopic(topic) || action.substringAfterLast(' ') != verb) return null
        return auxiliary.replaceFirstChar(Char::uppercaseChar) + " the $topic $action?"
    }

    private fun matchesTopic(topic: String) = topic.equals(noun, true) ||
        topic.substringBefore('-') in qualifiers && topic.substringAfter('-', "").equals(noun, true)

    private companion object {
        // Only generic categories can be added. In particular, do not introduce
        // a person's name, an account identifier or an inferred company.
        val qualifiers = setOf("Kfz", "KFZ", "PDF", "App", "IT", "API", "DSL", "Bahn", "SEPA", "USB", "WLAN")
        val german = Regex("""^Ich (?:prüfe|kläre|schaue|sehe|kontrolliere|ermittle)\b[^.!?;\n]{0,90}, ob """ +
            """(der|die|das) ((?:[A-Z][a-zA-Z]{1,4}-)?\p{L}{3,24}) ((?:bereits |schon )?)""" +
            """([a-zäöüß]{3,24}) (wurde|wurden|ist|sind)(?=[.,!?]| und |$)""")
        val englishPlan = Regex("""^I(?:'ll|’ll| will|'m|’m| am) (?:check|verify|checking|verifying)\b[^.!?;\n]{0,70} """ +
            """(?:whether|if) the ((?:[A-Z][a-zA-Z]{1,4}-)?[A-Za-z]{3,24}) (has|have|is|are|was|were) """ +
            """((?:already |been )?[a-z]{3,24})(?=[.,!?]| and |$)""")
    }
}
