package dev.t3talk.direct

import dev.t3talk.VoiceCheck

private val days = listOf("heute", "morgen", "übermorgen", "diese Woche", "nächste Woche", "Montag", "Dienstag", "Mittwoch",
    "Donnerstag", "Freitag", "Samstag", "Sonntag", "Wochenende").associateBy { it.comparableWords() }
private val periods = listOf("früh", "Vormittag", "Mittag", "Nachmittag", "Abend", "Nacht").associateBy { it.comparableWords() }
private val datePattern = Regex("\\b(" + days.keys.joinToString("|") + ")(?: (" + periods.keys.joinToString("|") + "))?\\b")
private val morning = Regex("""\b(guten|am|jeden) morgen\b""")
private val privateToken = Regex("""https?://|www\.|@|\d{5}|=|\w+_\w+""", RegexOption.IGNORE_CASE)
private const val TITLE_LIMIT = 60

private fun String.hasWord(pattern: String) = Regex("""\b(?:$pattern)\b""").containsMatchIn(this)

private fun safeRequest(message: String) = message.replace(Regex("""\S+""")) {
    if (it.value.length >= 25 || privateToken.containsMatchIn(it.value)) "·" else it.value
}
private val credentials = Regex("""\b(passwort|kennwort|password|pin|token|secret|api (?:key|schluessel))\b""")

private const val HEADING_LIMIT = 64
private val groupedNumber = Regex("""\+?\b\d{1,6}(?: \d{1,6}){2,}\b""")
private val preamble = Regex("""^[^,]{1,60} (?:gut|super|prima|perfekt), (?:nur|aber) """, RegexOption.IGNORE_CASE)
private val reference = Regex("""^(?:(?:das|es|dies) (?:bitte )?(?:beheben|machen|ändern|prüfen|reparieren)|(?:fix|check) (?:it|that))\??$""", RegexOption.IGNORE_CASE)
private val leadIn = Regex("""^(?:ähm?|aehm?|hallo|hey|guten (?:morgen|tag|abend)|also|okay|ok|ja|gut|danke|vielen dank|""" +
    """ach so|alles klar|außerdem|ehrlich gesagt|und|bitte|nebenbei|parallel(?: dazu)?|please|thanks|well)(?:[\s,.!:]+|$)""", RegexOption.IGNORE_CASE)
private val polite = Regex("""^(?:(?:kannst|könntest|würdest) du |(?:can|could|would) you )""" +
    """(?:(?:mir|uns|bitte|doch|einmal|mal|kurz|please|just|quickly) )*""", RegexOption.IGNORE_CASE)
private val requestStart = Regex("""^(?:wie|was|wer|wo|wann|warum|wieso|welche\w*|kannst|könntest|würdest|""" +
    """prüfe?|ändere?|zeige?|suche?|erstelle?|schreibe?|erkläre?|vergleiche?|what|how|why|where|when|who|can|could|would) """, RegexOption.IGNORE_CASE)
private val restart = Regex("""\b(?:der|die|das|den|dem|ein|eine|einen|einem),? (?:ähm?|aehm?|öhm?|also),? (?=(?:der|die|das|den|dem|ein|eine|einen|einem)[, ])""" +
    """|\b(?:the|an?),? (?:uh|um),? (?=(?:the|an?)[, ])""", RegexOption.IGNORE_CASE)
private val repeatedStart = Regex("""^(\p{L}{1,15} \p{L}{1,15}),? (?:ähm?|aehm?|öhm?|uh|um),? \1 """, RegexOption.IGNORE_CASE)
private val hesitation = Regex(""",? (?:ähm?|aehm?|öhm?|uh),?(?= |$)""", RegexOption.IGNORE_CASE)
private val germanCheck = Regex("""^(?:wurden?|wird|werden|ist|sind|war|waren|hat|haben|ob) (?:(?:schon|bereits|denn|eigentlich|jetzt|heute) ){0,3}""" +
    """(?:der|die|das|ein|eine) (\p{L}[\p{L}-]{2,23})(?= |[?,!]|$)""", RegexOption.IGNORE_CASE)
private val englishCheck = Regex("""^(?:has|have|is|are|was|were|did|whether|if) (?:the|an?) ([a-z][a-z-]{2,23})(?= |[?,!]|$)""", RegexOption.IGNORE_CASE)
private val preserve = Regex("""\d|\b(?:nicht|nichts|nie|niemals|kein(?:e[nrms]?|s)?|ohne|weder|not|never|no|without)\b""", RegexOption.IGNORE_CASE)
private val acronym = Regex("""(?:^| )[A-Z]{2,}(?=[ ,.!?-]|$)""")
private val qualifier = Regex("""^(?:für|bei|von|vom|zur|zum|for|from|about|ich meine|ich meinte|i mean) """, RegexOption.IGNORE_CASE)
private val correction = Regex("""^(?:ich meine|ich meinte|i mean) (?:(?:der|die|das|den|the) )?(\p{L}[\p{L}\d-]{1,22})$""", RegexOption.IGNORE_CASE)
private val namedQualifier = Regex("""^(?:für|bei|von|vom|zur|zum|for|from|about) (?:(?:der|die|das|den|the) )?(\p{L}{2,12}\d{1,4})(?:-\p{L}+)?$""", RegexOption.IGNORE_CASE)
private val sentenceEnd = Regex("""[?.!]\s""")
private val questionLead = Regex("""^(?:sagen|prüfen|nachsehen|schauen|check|tell me),? """, RegexOption.IGNORE_CASE)
private val finalVerb = Regex(""" ([a-zäöüß]{3,24})(?: (?:wurde|wurden|ist|sind))?\??$""")

private data class SpokenRequest(val text: String, val check: VoiceCheck? = null)

private fun checkTitle(text: String, next: String): VoiceCheck? {
    if (preserve.containsMatchIn(text) || acronym.containsMatchIn(text)) return null
    val question = text.replaceFirst(polite, "").replaceFirst(questionLead, "")
    val noun = germanCheck.find(question)?.groupValues?.get(1)?.takeIf { it.first().isUpperCase() }
    val subject = noun ?: englishCheck.find(question)?.groupValues?.get(1) ?: return null
    val name = correction.matchEntire(next)?.groupValues?.get(1)?.takeIf { it.first().isUpperCase() || it.any(Char::isDigit) }
        ?: namedQualifier.matchEntire(next)?.groupValues?.get(1)
    val verb = finalVerb.find(question)?.groupValues?.get(1)
    return VoiceCheck(subject, verb, english = noun == null, name = name)
}

private fun spokenRequest(message: String): SpokenRequest {
    val sentences = safeRequest(message.replace(groupedNumber, "·")).replace(Regex("""\s+"""), " ").trim()
        .split(Regex("""(?<=[!?]|[^\d]\.) """))
        .map { sentence ->
            var text = sentence.replaceFirst(preamble, "")
            while (leadIn.containsMatchIn(text)) text = text.replaceFirst(leadIn, "")
            text.trimEnd('.', '!')
        }.filter { it.any(Char::isLetter) }
    // A follow-up like "Kannst du das beheben?" refers to the preceding problem.
    val selected = sentences.firstOrNull {
        (requestStart.containsMatchIn(it) || it.endsWith('?')) &&
            !reference.containsMatchIn(it.replaceFirst(polite, ""))
    } ?: sentences.firstOrNull() ?: return SpokenRequest("")
    val next = sentences.getOrNull(sentences.indexOf(selected) + 1).orEmpty()
    val repaired = selected.replace(restart, "")
    val text = repaired.replaceFirst(repeatedStart, "$1 ").replace(hesitation, "")
    val disrupted = repaired != selected || text != selected && text.length > HEADING_LIMIT || qualifier.containsMatchIn(next)
    val check = if (disrupted) checkTitle(text, next) else null
    return SpokenRequest(text, check)
}

/** Re-evaluate the original utterance for older paired services as well. */
internal fun provisionalCheck(message: String): VoiceCheck? {
    if (!hesitation.containsMatchIn(message) && !restart.containsMatchIn(message) && !sentenceEnd.containsMatchIn(message)) return null
    if (credentials.containsMatchIn(message.comparableWords())) return null
    return spokenRequest(message).check
}

internal fun containsCredentials(text: String): Boolean =
    credentials.containsMatchIn(text.comparableWords())

internal fun redactPrivate(text: String): String =
    safeRequest(text.replace(groupedNumber, "·"))

private val micCheckAndLead = Regex(
    """^(?:(?:ähm?|aehm?|öhm?|hallo|hey|hi|moin|guten (?:morgen|tag|abend)|okay|ok|also|ja|gut|bitte|""" +
        """sag(?:e)? mal|hör(?:e)? mal|hoer(?:e)? mal|bist du da|hörst du mich|hoerst du mich|""" +
        """kannst du mich (?:gut )?hören|kannst du mich verstehen|""" +
        """ich wollte (?:mal )?(?:kurz )?(?:wissen|fragen)(?:,? ob)?)(?:[\s,.!:?]+|$))+""",
    RegexOption.IGNORE_CASE,
)
private val bareConfirmationWords = setOf(
    "ja", "okay", "ok", "genau", "richtig", "stimmt", "gerne", "gern", "klar", "gut", "super",
    "perfekt", "alles", "mach", "mache", "das", "es", "mal", "bitte", "weiter", "danke", "jo", "jep",
    "yes", "sure", "yep", "yeah", "please", "go", "ahead", "do", "it", "continue",
)
private val extraActions = mapOf(
    "aufrufen" to Regex("(?:aufruf|oeffn|öffn)(?:e|en)?"),
    "auflisten" to Regex("(?:auflist|anzeig|nenn)(?:e|en)?"),
    "bestellen" to Regex("(?:bestell|kauf)(?:e|en)?"),
    "senden" to Regex("(?:send|schick)(?:e|en)?"),
    "löschen" to Regex("(?:loesch|lösch|entfern)(?:e|en)?"),
    "starten" to Regex("(?:start|ausfuehr|ausführ)(?:e|en)?"),
)
private val extraIgnored = setOf(
    "hoeren", "hoerst", "mich", "dich", "verstehen", "aktuell", "aktuelle", "aktuellen", "gerade",
    "bitte", "mal", "wollte", "wollen", "nach", "noch", "schon", "etwas", "dinge", "sachen",
    "hersteller", "dort", "davon", "dazu", "damit", "dieser", "diese", "dieses", "welches",
)

private fun isBareConfirmation(text: String): Boolean {
    val words = text.comparableWords().split(' ').filter { it.isNotBlank() }
    return words.isEmpty() || words.size <= 3 && words.all { it in bareConfirmationWords }
}

private fun cleanConcise(text: String): String {
    var result = redactPrivate(text).replace(Regex("""\s+"""), " ").replaceFirst(Regex("""^[?.!,;:\s]+"""), "").trim()
    result = result.replaceFirst(micCheckAndLead, "")
    result = result.replaceFirst(preamble, "")
    while (leadIn.containsMatchIn(result)) result = result.replaceFirst(leadIn, "")
    if (polite.containsMatchIn(result)) {
        result = result.replaceFirst(polite, "").replaceFirst(Regex("""(?i)^sagen,? """), "")
    }
    return result.replace(Regex("""(?i),? (?:bitte|please)(?=[.?!]*$)"""), "")
        .replace(Regex("""[.!]+$"""), "")
        .replace(Regex("·(?: ·)*"), "…")
        .trim()
}

private fun conciseTopic(text: String): String? {
    val words = Regex("""\p{L}[\p{L}\d]*(?:-[\p{L}\d]+)*|[.,?!;:]""").findAll(text).map { it.value }.toList()
    val keys = words.map { it.comparableWords() }
    val allActions = actions + extraActions
    val verbs = keys.mapIndexed { i, key ->
        if (article.matches(keys.getOrNull(i - 1).orEmpty())) null
        else allActions.entries.firstOrNull { it.value.matches(key) }?.key
    }
    val verbIndex = verbs.indexOfFirst { it != null }
    val action = verbIndex.takeIf { it >= 0 }?.let { verbs[it] }.orEmpty()
    val candidates = words.indices.filter {
        verbs[it] == null && keys[it].length >= 3 && keys[it] !in ignored && keys[it] !in extraIgnored &&
            keys[it] !in days && keys[it] !in periods
    }
    if (candidates.isEmpty()) return null
    val nouns = candidates.filter { words[it].first().isUpperCase() }.ifEmpty { candidates }
    val start = nouns.firstOrNull { verbIndex < 0 || it > verbIndex } ?: nouns.first()
    val head = words[start].replaceFirstChar { it.uppercase() }
    var end = start + 1
    if (connector.matches(keys.getOrNull(end).orEmpty())) {
        end++
        if (article.matches(keys.getOrNull(end).orEmpty())) end++
    }
    val tail = if (end in nouns && keys[start] != keys[end])
        " " + words.subList(start + 1, end + 1).joinToString(" ") else ""
    val phrase = (head + tail).trim()
    val full = if (action.isNotEmpty() && !phrase.contains(action, ignoreCase = true)) "$phrase $action" else phrase
    return full.takeIf { it.length in 3..52 } ?: phrase.takeIf { it.length in 3..52 }
}

/** Short, readable task heading for run cards. Never clips rambling transcripts mid-sentence. */
internal fun conciseSubject(message: String, context: String, project: String): String {
    if (containsCredentials(message)) return "Zugangsdaten"
    provisionalCheck(message)?.let { return it.title }
    if (isBareConfirmation(message) && context.isNotBlank()) {
        val lines = context.lines().map { it.trim() }.filter { it.isNotBlank() }
        val chosen = lines.lastOrNull { it.startsWith("Assistant:") }
            ?.removePrefix("Assistant:")?.trim()
            ?: lines.lastOrNull { it.startsWith("User:") }
                ?.removePrefix("User:")?.trim()
        if (!chosen.isNullOrBlank()) {
            val fromCtx = conciseSubject(chosen, "", project)
            if (fromCtx.isNotBlank() && fromCtx != "Sprachauftrag" && fromCtx != "Rückfrage" &&
                !fromCtx.startsWith("Sprachauftrag · ")) return fromCtx
        }
    }
    val cleaned = cleanConcise(message)
    if (cleaned.none(Char::isLetter)) return "Sprachauftrag"
    val wordCount = cleaned.split(' ').count { it.isNotBlank() }
    if (cleaned.length <= 56 && wordCount <= 10 && !cleaned.contains('…') && !cleaned.contains("...")) {
        return cleaned.replaceFirstChar { it.uppercase() }
    }
    conciseTopic(cleaned)?.let { return it }
    val fallback = taskSubject(cleaned, project)
    return if (fallback.isNotBlank()) fallback else "Sprachauftrag"
}

/** The call card describes one run, even when the thread has a different native title. */
internal fun callHeading(message: String): String {
    if (credentials.containsMatchIn(message.comparableWords())) return "Zugangsdaten"
    val request = spokenRequest(message)
    request.check?.let { return it.title }
    var text = request.text
    if (polite.containsMatchIn(text)) {
        text = text.replaceFirst(polite, "").replaceFirst(Regex("""(?i)^sagen,? """), "").removeSuffix("?")
    }
    text = text.replace(Regex("""(?i),? (?:bitte|please)(?=\??$)"""), "").replace(Regex("·(?: ·)*"), "…").trim()
    if (text.none(Char::isLetter)) return "Sprachauftrag"
    text = text.replaceFirstChar { it.uppercase() }
    if (text.length <= HEADING_LIMIT) return text
    return text.take(HEADING_LIMIT).substringBeforeLast(' ')
        .replace(Regex("""(?i) (?:vom|von|für|mit|der|die|das|den|dem|des|und|oder|im|in|am|auf|zum|zur)$"""), "")
        .trimEnd(',', ';', ':') + "…"
}

/** Temporary thread name while T3 generates its own title. */
internal fun taskSubject(message: String, project: String): String {
    provisionalCheck(message)?.let { return it.title }
    val safe = safeRequest(message)
    val text = safe.comparableWords()
    if (credentials.containsMatchIn(text)) return "Zugangsdaten"
    val day = datePattern.find(text.replace(morning, " "))?.let {
        val (date, period) = it.destructured
        days.getValue(date) + periods[period]?.let { part -> " $part" }.orEmpty()
    }
    val time = when (day) {
        null -> ""
        "Wochenende" -> " fürs Wochenende"
        else -> " für $day"
    }
    if (text.hasWord("kalender|termine?|meetings?")) return when {
        text.hasWord("absagen|stornieren") || text.hasWord("sag(?:e|st)?") &&
            Regex("""\bab(?: bitte)?$""").containsMatchIn(text) -> "Termin absagen"
        text.hasWord("""verschieb\w*|verleg\w*""") -> "Termin verschieben"
        text.hasWord("""trag|trage|eintragen|anlegen|plane|erstelle|buch\w*""") -> "Termin einplanen" + time
        else -> "Termine" + time.ifBlank { " im Kalender" }
    }
    if (text.hasWord("wetter|regen|temperatur|wettervorhersage")) return "Wettervorhersage" + time
    if (text.hasWord("tests?|builds?|compile|kompilieren")) return "Build und Tests"
    if (text.hasWord("mails?|emails?|posteingang")) return "Posteingang"
    if (text.hasWord("zug|bahn|s bahn|ice|bus") && text.hasWord("verspaetung|abfahrt|wann|faehrt"))
        return "Abfahrten und Verspätungen" + time

    val meal = when {
        text.hasWord("fruehstueck|fruehstuecken") -> "Frühstück"
        text.hasWord("mittagessen|zu mittag") -> "Mittagessen"
        text.hasWord("abendessen|abendbrot|zu abend") -> "Abendessen"
        else -> null
    }
    val date = day?.let { if (it.first().isUpperCase()) " am $it" else " $it" }.orEmpty()
    if (meal == null) {
        if (text.hasWord("was essen wir") || text.hasWord("was gibts?") && text.hasWord("zu essen"))
            return "Was gibt’s$date zu essen?"
    } else {
        if (text.hasWord("wann|wie spaet|wie viel uhr") && text.hasWord("gibt|gibts|ist|fruehstuecken"))
            return "Wann gibt’s$date $meal?"
        if (text.hasWord("wo") && text.hasWord("gibt|gibts|fruehstuecken")) return "Wo gibt’s$date $meal?"
        if (text.hasWord("einkaufen|besorgen")) return "Einkauf fürs $meal$date"
        if (text.hasWord("ideen?|vorschlaege|vorschlagen|alternativen?|empfiehlst") ||
            text.hasWord("kann ich|koennen wir|koennten?|soll(?:te)?n?") && text.hasWord("essen|kochen|machen|fruehstuecken"))
            return "Ideen fürs $meal$date"
        if (text.hasWord("was gibt|was gibts|was essen wir|was wir essen|zu essen|was fruehstuecken wir"))
            return "Was gibt’s$date zum $meal?"
        if (text.hasWord("plan(?:e|en)?")) return "$meal$time planen"
    }
    return shortSubject(safe, time) ?: when {
        text.hasWord("sonst|warum|wieso|noch was|noch ?mal|wie sieht|weiter") -> "Rückfrage"
        project.isBlank() -> "Sprachauftrag"
        else -> ("Sprachauftrag · " + project).take(TITLE_LIMIT).dropLastWhile { it.isHighSurrogate() }
    }
}

// Prefer the object of the request and keep its connecting words ("Fehler beim Login").
private val actions = mapOf(
    "einrichten" to Regex("installier(?:e|en)?|einrichten|richte?"),
    "korrigieren" to Regex("(?:reparier|fix|beheb|korrigier)(?:e|en)?"),
    "erstellen" to Regex("(?:erstell|schreib|bau)(?:e|en)?|anlegen|entwirf"),
    "recherchieren" to Regex("(?:recherchier|such|find)(?:e|en)?|raussuchen"),
    "prüfen" to Regex("(?:(?:ueber)?pruef|check|kontrollier)(?:e|en)?"),
    "verbessern" to Regex("verbesser(?:e|n)?"),
    "anpassen" to Regex("aender(?:e|n)?|anpassen"),
    "verschieben" to Regex("verschieb(?:e|en)?"),
    "planen" to Regex("plan(?:e|en)?"),
    "vergleichen" to Regex("vergleich(?:e|en)?"),
    "erklären" to Regex("erklaer(?:e|en)?"),
    "zusammenfassen" to Regex("fass(?:e|en)?|zusammenfassen"),
)
private val ignored = ("ach aeh aehm also einfach ich bitte uns von die der diese dieser diesen das dem den des dann doch dir " +
    "ein eine einem einen einer einmal erst etwas fuer fuers gerne gleich gut hallo hast habe hey hier jetzt kann kannst " +
    "koenntest kurz lass mach mache mal mein meine meinen mir mich mhm nach nee noch nun nur oder okay parallel separat " +
    "nebenbei raus sag sage schau schaue schon sehr sein und vor was welche welcher welchen wie wir soll wird zum zur ist " +
    "sind hat dazu auch dass bei eigenen neuen neue thread projekt team auf aus mit zeige zeig guck gib dies gerade grad " +
    "sonst ausserdem danke zuerst denn beim vom guten gibt gibts eigentlich eben genau vielleicht uebrigens frage pass " +
    "wuerde wuerdest wuerden koennen koennte koennten moechte brauche wollte will geht ueber warum wieso wann wieviel " +
    "welches wer naechste woche zusammen sagen zeigen vielen dank sieht nochmal genauer damit weiter kommt funktioniert " +
    "wieder besonders muss moechtest nicht sie ihn ihr the you can could would please quickly look tell show what there for and")
    .split(' ').toSet()
private val connector = Regex("fuers?|von|vom|beim|bei|im|in|mit|auf|zum|zur|aus|ueber|nach|und|oder|der|des")
private val article = Regex("der|die|das|den|dem|des")
private val questionWord = Regex("""wie|wann|was|wo|wer|warum|wieso|welche\w*|kannst|koenntest""")

private fun shortSubject(text: String, time: String): String? {
    val words = Regex("""\p{L}[\p{L}\d]*(?:-[\p{L}\d]+)*|[.,?!;:·]""").findAll(text).map { it.value }.toList()
    val keys = words.map { it.comparableWords() }
    val verbs = keys.mapIndexed { i, key ->
        if (article.matches(keys.getOrNull(i - 1).orEmpty())) null
        else actions.entries.firstOrNull { it.value.matches(key) }?.key
    }
    val comparison = keys.indices.firstOrNull { keys[it] == "zwischen" && keys.getOrNull(it - 1) == "unterschied" }
    val verb = verbs.indices.firstOrNull { verbs[it] != null }
    val action = if (comparison != null) " vergleichen" else verb?.let { " " + verbs[it] }.orEmpty()
    val cue = comparison ?: verb ?: keys.indexOfFirst(questionWord::matches)
    val from = (0 until cue).lastOrNull { words[it] in ".,!?;:" }?.plus(1) ?: 0
    val next = (cue + 1 until words.size).firstOrNull { words[it] in ".,!?;:" } ?: words.size
    val all = words.indices.filter {
        verbs[it] == null && keys[it].length >= 3 && keys[it] !in ignored && keys[it] !in days &&
            (time.isEmpty() || keys[it] !in periods)
    }
    val candidates = all.filter { cue >= 0 && it in from until next }.ifEmpty { all }
    val topics = candidates.filter { words[it].first().isUpperCase() }.ifEmpty { candidates }
    val start = topics.firstOrNull { it > cue } ?: topics.firstOrNull() ?: return null
    val head = words[start].replaceFirstChar { it.uppercase() }
    var end = start + 1
    if (connector.matches(keys.getOrNull(end).orEmpty())) {
        end++
        if (article.matches(keys.getOrNull(end).orEmpty())) end++
    }
    val tail = if (end in topics && keys[start] != keys[end])
        " " + words.subList(start + 1, end + 1).joinToString(" ") else ""
    return listOf(head + tail + time, head + tail, head).map { it + action }.firstOrNull { it.length <= TITLE_LIMIT }
}
