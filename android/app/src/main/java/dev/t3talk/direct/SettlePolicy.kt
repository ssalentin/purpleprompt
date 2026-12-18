package dev.t3talk.direct

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/**
 * Pure-Kotlin auto-settle eligibility classifier and `t3_thread_read` snapshot validator
 * for direct standard T3 MCP operation without a separate gateway.
 */
internal object SettlePolicy {
    enum class Decision { READY, WAIT, KEEP, NEED_MESSAGES }

    private val LINE_SPLIT_RE = Regex("\\r?\\n")
    private val LIST_LINE_RE = Regex("\\n[\\s\\u00A0]*(?:[-*•]|\\d+[.)])[\\s\\u00A0]")
    private val WHITESPACE_RE = Regex("[\\s\\u00A0]+")
    private val CODE_OR_FLAG_RE = Regex("`|[\\s\\u00A0]--[a-zA-Z0-9]")
    private val URL_RE = Regex("(?i)https?://\\S+")
    private val END_PUNCT_RE = Regex("[.?!\\s\\u00A0]+$")
    private val MID_SENTENCE_PUNCT_RE = Regex("[.!;][\\s\\u00A0]+\\p{L}")
    private val PARAGRAPH_SPLIT_RE = Regex("\\r?\\n[\\s\\u00A0]*\\r?\\n")
    private val TRAILING_MD_RE = Regex("[\\s\\u00A0*_~`]+$")
    private val COMBINING_MARKS_RE = Regex("\\p{M}+")
    private val NON_ALNUM_RE = Regex("[^\\p{L}\\p{Nd}]+")

    private val FILE_OR_PATH_RE = Regex(
        "(?i)\\b[\\w.-]+\\.(?:ts|tsx|js|jsx|mjs|cjs|kt|kts|java|py|rb|go|rs|c|cc|cpp|h|hpp|cs|swift|php|sh|bash|zsh|json|ya?ml|toml|xml|html|css|scss|sql|gradle|md|dockerfile)\\b" +
            "|(?:^|[\\s\"'`(])(?:src|test|tests|server|android|app|lib|dist|packages|scripts|deploy)/[\\w./-]+",
    )

    private val LEAD_IN_RE = Regex(
        "(?iu)^(?:" +
            "(?:aehm?|ähm+|äh|aeh|oehm?|öhm?|ehm?|mhm+|mm+|hm+|hmm+|ah+|oh+|uh+|um+|" +
            "ach(?: so| ja)?|also|ja|jap|jo|gut|genau|richtig|stimmt|na(?: gut| ja| klar)?|naja|klar|prima|" +
            "danke(?: dir| schön| schoen| sehr)?|vielen dank|alles klar|super|perfekt|" +
            "übrigens|uebrigens|apropos|by the way|anyway|alright|all right|well|" +
            "und|dann|hey|hi|hallo|hello|guten (?:morgen|tag|abend)|servus|moin|grüß dich|gruess dich|" +
            "okay|ok|du|hör mal|hoer mal|sag mal|kurze frage|eine kurze frage|mal eine frage|noch eine (?:kurze )?frage|" +
            "quick question|one quick question|excuse me|entschuldigung|verzeihung)" +
            "(?: (?:liebes? )?(?:t3(?: talk| code)?|purple prompt))?[\\s\\u00A0,.:!]+" +
            "|(?:t3(?: talk| code)?|purple prompt)[\\s\\u00A0]*[,.:!][\\s\\u00A0,.:!]*" +
            ")+",
    )

    private val QUESTION_INTRO_RE = Regex(
        "(?iu)^(?:" +
            "(?:ich (?:wollte|möchte|moechte|würde|wuerde) (?:dich )?(?:gerne? |mal |kurz |eben )*(?:wissen|fragen)" +
            "|ich (?:hätte|haette) (?:da )?(?:noch )?(?:mal )?eine (?:kurze )?frage" +
            "|sag mir (?:bitte )?mal" +
            "|i (?:wanted|would like|just wanted) to (?:ask|know))" +
            "(?![\\s\\u00A0,.:!]*(?:ob|if|whether)\\b)[\\s\\u00A0,.:!]+" +
            ")+",
    )

    private val SIDE_TASK_PREFIX_RE = Regex(
        "(?iu)^(?:" +
            "(?:bitte |mal |kurz |eben |in |im |als |für |fuer |einen? |einem |einer |(?:starte|mach|mache|öffne|oeffne|leg|lege) )*" +
            "(?:kurze[\\p{L}]* )?(?:neue[\\p{L}]*|separate[\\p{L}]*|eigene[\\p{L}]*|parallele[\\p{L}]*|andere[\\p{L}]*) " +
            "(?:thread|auftrag|aufgabe|chat)\\b(?: an| auf)?(?: (?:nebenbei|separat|parallel(?: dazu)?))?[\\s\\u00A0,.:!\\-–]+" +
            "|(?:als )?(?:nebenauftrag|nebenaufgabe)\\b[\\s\\u00A0,.:!\\-–]+" +
            "|(?:(?:mal |kurz |eben |ganz |nur )?(?:nebenbei|nebenher|separat|parallel(?: dazu)?|unabhängig davon|unabhaengig davon)|in parallel|on the side)[\\s\\u00A0,.:!\\-–]+" +
            "|(?:(?:please |just )?(?:as a |in a |start a |open a )?(?:new|separate|parallel|side) (?:thread|task|chat))[\\s\\u00A0,.:!\\-–]+" +
            ")",
    )

    private val PROJECT_PREFIX_RE = Regex(
        "(?iu)^(?:(?:in|im|bei|unter|für|fuer|for) (?:(?:dem|das) projekt |projekt |project )?[\\p{L}\\d_-]+(?: [\\p{L}\\d_-]+){0,2}[\\s\\u00A0]*[:,][\\s\\u00A0]*)",
    )

    private val MULTI_ACTION_RE = Regex(
        "\\b(?:und dann|danach|anschliessend|ausserdem|zusaetzlich|darueber hinaus|im anschluss|als naechstes|zuerst|and then|afterwards|after that|additionally|in addition|furthermore|once done|when done|and also)\\b",
    )

    private val FIRST_THEN_RE = Regex("\\b(?:erst|first) .{2,60} \\b(?:dann|und dann|then)\\b")

    private val CHAINED_VERB_RE = Regex(
        "\\b(?:und|and|sowie|oder|or) (?:bitte |mal |kurz |auch |noch |nebenbei |separat |please |also |just |quickly )*" +
            "(?:schau|schaue|guck|gucke|sieh|pruef|pruefe|lies|zeig|zeige|sag|sage|gib|finde|such|suche|liste|nenne|check|look|show|tell|read|list|find|mach|mache|tu|lass)\\b",
    )

    private val CHAINED_QUESTION_RE = Regex(
        "\\b(?:und|and|sowie) (?:" +
            "(?:kannst|koenntest|wuerdest|magst) du|(?:can|could|would|will) you|" +
            "habe ich|haben wir|hast du|gibt es|do i|do we|are there|is there|" +
            "what (?:is|are|s)\\b|how (?:is|are)\\b|wie (?:wird|ist|steht)\\b|was (?:steht|stehen|ist|sind)\\b" +
            ")\\b",
    )

    private val CONDITIONAL_MUTATION_RE = Regex(
        "\\b(?:falls|wenn|sobald|if|when|once) .{2,70} \\b(?:dann |then )?" +
            "(?:schick\\w*|send\\w*|erstell\\w*|trag\\w*|loesch\\w*|aender\\w*|buch\\w*|bestell\\w*|ruf\\w*|create|delete|update|cancel|book|notify|remind)\\b",
    )

    private val OPEN_ENDED_RE = Regex(
        "^(?:bitte |please |kannst du (?:mir )?(?:bitte )?|(?:can|could) you (?:please )?)?(?:erklaer\\w*|explain|brainstorm\\w*|hilf mir|help me)\\b" +
            "|^(?:was|wie) soll(?:en|te|ten)? (?:ich|wir)\\b" +
            "|^(?:what|how) should (?:i|we)\\b",
    )

    private val DE_MUTATION_VERBS_RE = Regex(
        "\\b(?:erstell|erstelle|erstellen|anlegen|hinzufuegen|schreib|schreibe|schreiben|verfass|verfasse|verfassen|" +
            "notier|notiere|notieren|speicher|speichere|speichern|eintragen|buche|buchen|bestell|bestelle|bestellen|" +
            "reservier|reserviere|reservieren|plane|planen|einplanen|organisier|organisiere|organisieren|einrichten|" +
            "generier|generiere|generieren|erzeug|erzeuge|erzeugen|entwirf|entwerfen|aender|aendere|aendern|abaendern|" +
            "bearbeit|bearbeite|bearbeiten|editier|editiere|editieren|aktualisier|aktualisiere|aktualisieren|" +
            "modifizier|modifiziere|modifizieren|anpassen|ersetz|ersetze|ersetzen|umbenennen|verschieb|verschiebe|verschieben|" +
            "verleg|verlege|verlegen|konfigurier|konfiguriere|konfigurieren|synchronisiere|synchronisieren|" +
            "umstellen|einstellen|aktivier|aktiviere|aktivieren|deaktivier|deaktiviere|deaktivieren|" +
            "einschalten|ausschalten|umschalten|setz|setze|setzen|zuruecksetzen|loesch|loesche|loeschen|" +
            "entfern|entferne|entfernen|stornier|storniere|stornieren|absagen|archivier|archiviere|archivieren|" +
            "bereinig|bereinige|bereinigen|aufraeumen|leere|leeren|verwirf|verwerfen|kuendig|kuendige|kuendigen|" +
            "sende|senden|schick|schicke|schicken|antworte|antworten|beantworte|beantworten|weiterleiten|" +
            "ueberweis|ueberweise|ueberweisen|bezahl|bezahle|bezahlen|zahle|zahlen|kauf|kaufe|kaufen|" +
            "erinnere|erinnern|benachrichtige|benachrichtigen|anrufen|poste|posten|veroeffentliche|veroeffentlichen|" +
            "teile|teilen|abspielen|pausiere|pausieren|herunterladen|runterladen|hochladen|" +
            "starte|starten|stopp|stoppe|stoppen|beende|beenden|unterbrich|unterbrechen|erledige|erledigen|bereite|vorbereiten)\\b",
    )

    private val DE_SEPARABLE_MUTATION_RE: List<Regex> = listOf(
        Regex("\\b(?:leg|lege) .{1,60} \\ban\\b"),
        Regex("\\b(?:fueg|fuege) .{1,60} \\bhinzu\\b"),
        Regex("\\b(?:trag|trage) .{1,60} \\bein\\b"),
        Regex("\\b(?:richt|richte) .{1,60} \\bein\\b"),
        Regex("\\b(?:pass|passe) .{1,60} \\ban\\b"),
        Regex("\\b(?:benenn|benenne) .{1,60} \\bum\\b"),
        Regex("\\b(?:stell|stelle) .{1,60} \\b(?:ein|um|ab|an|aus|zurueck)\\b"),
        Regex("\\b(?:stell|stelle|stellen)\\b .{0,40}\\b(?:wecker|timer|alarm)\\b|\\b(?:wecker|timer|alarm)\\b .{0,40}\\b(?:stell|stelle|stellen)\\b"),
        Regex("\\b(?:schalt|schalte) .{1,60} \\b(?:ein|aus|um|an)\\b"),
        Regex("\\b(?:sag|sage) .{1,60} \\bab\\b"),
        Regex("\\b(?:raeum|raeume) .{1,60} \\bauf\\b"),
        Regex("\\b(?:leit|leite) .{1,60} \\bweiter\\b"),
        Regex("\\b(?:ruf|rufe) .{1,60} \\ban\\b"),
        Regex("\\b(?:spiel|spiele) .{1,60} \\b(?:ab|vor)\\b"),
        Regex("\\b(?:lad|lade) .{1,60} \\b(?:herunter|runter|hoch)\\b"),
        Regex("\\b(?:fuehr|fuehre) .{1,60} \\baus\\b"),
        Regex("\\b(?:mach|mache) (?!ich\\b|wir\\b|das sinn\\b|es sinn\\b)"),
    )

    private val EN_MUTATION_VERBS_RE = Regex(
        "\\b(?:create|creating|add|adding|write|writing|compose|composing|draft|drafting|save|saving|insert|inserting|" +
            "reserve|reserving|reschedule|rescheduling|generate|generating|change|changing|edit|editing|modify|modifying|" +
            "update|updating|adjust|adjusting|replace|replacing|rename|renaming|move|moving|configure|configuring|" +
            "enable|enabling|disable|disabling|toggle|toggling|reset|resetting|delete|deleting|remove|removing|" +
            "cancel|canceling|cancelling|archive|archiving|cleanup|purge|purging|discard|discarding|unsubscribe|" +
            "revoke|revoking|send|sending|reply|replying|respond|responding|forward|forwarding|transfer|transferring|" +
            "pay|paying|buy|buying|purchase|purchasing|remind|reminding|notify|notifying|publish|publishing|" +
            "download|downloading|upload|uploading|pause|pausing|stop|stopping|start|starting|launch|launching|" +
            "restart|restarting|reboot|kill|execute|executing|turn on|turn off|switch to|set up|clean up|put .{1,40} on)\\b",
    )

    private val EN_CONTEXTUAL_MUTATION_RE = Regex(
        "(?:^(?:please |just |quickly )*|\\b(?:can|could|would|will) you (?:please |quickly |just )*|\\bplease |\\blet s |\\bi want you to |\\bgo ahead and |\\bto )" +
            "(?:book|order|schedule|clear|play|post|set|make|run|email|message|call|share|sync)\\b",
    )

    private val CODING_OR_DEEP_WORK_RE = Regex(
        "\\b(?:implement\\w*|programmier\\w*|coden|code|codebase|quellcode|fix|fixe|fixen|fixed|beheb\\w*|reparier\\w*|" +
            "debug\\w*|refactor\\w*|refaktor\\w*|optimier\\w*|optimize|migrier\\w*|migrate|migration|kompilier\\w*|compile|" +
            "build|builds|baue|bauen|deploy\\w*|install\\w*|deinstall\\w*|uninstall\\w*|upgrad\\w*|downgrad\\w*|" +
            "commit\\w*|push\\w*|merge\\w*|rebase\\w*|checkout|klon\\w*|clone|formatier\\w*|lint\\w*|linter|typecheck\\w*|" +
            "teste|testen|patch\\w*|scaffold\\w*|review|reviewe|reviewen|analysier\\w*|analyze|analyse|untersuch\\w*|" +
            "investigate|audit\\w*|konzipier\\w*|dokumentier\\w*|document|recherchier\\w*|research|zusammenfass\\w*|summarize|" +
            "uebersetz\\w*|translate|skript|script|bug|bugs|bugfix|hotfix|stacktrace|exception|segfault|regression|" +
            "repository|repo|worktree|branch|pull request|merge request|unit tests?|integrationstests?|test suite|tests|" +
            "pipeline|dockerfile|typescript|javascript|kotlin|python|rust|golang|sql|gradle|adb|apk|git|npm|pnpm|yarn|cargo|docker|" +
            "backend|frontend|compiler|endpunkt|endpoint|oauth|funktion|methode|klasse|komponente|subagent\\w*|workflow\\w*|" +
            "fehlschlaegt|fehlgeschlagen|syntaxfehler)\\b|\\bschlaegt .{1,40} \\bfehl\\b",
    )

    private val POLITE_LEAD_RE = Regex(
        "^(?:(?:bitte|mal|kurz|eben|schnell|doch|nebenbei|separat|parallel(?: dazu)?|please|just|quickly|in parallel|on the side) )+",
    )

    private val CORE_KNOW_INTRO_RE = Regex(
        "^(?:ich wuerde (?:gerne )?wissen|ich moechte (?:gerne )?wissen|ich wuesste gerne|i would like to know|i want to know) (?!ob\\b|if\\b|whether\\b)",
    )

    private val DIRECT_QUESTION_STARTER_RE = Regex(
        "^(?:was|wann|wo|wohin|woher|wer|wem|wen|wessen|welche[rnsm]?|wie(?: ?viel(?:e)?)?|warum|wieso|weshalb|" +
            "womit|woran|worauf|worueber|wofuer|gibt es|gab es|ist|sind|war|waren|wird|werden|" +
            "habe ich|haben wir|hast du|hat|steht|stehen|liegt|liegen|laeuft|laufen|kommt|kommen|kam|" +
            "faehrt|fahren|fliegt|beginnt|startet|endet|oeffnet|schliesst|stimmt es|weiss(?:t)? du|" +
            "what|when|where|who|whom|whose|which|how|why|is|are|was|were|will|do i|do we|does|did|has|have i|have we|any)\\b",
    )

    private const val DE_ADVERBS = "(?:bitte |mal |kurz |eben |schnell |nebenbei |separat |parallel(?: dazu)? )*"

    private val DE_LOOKUP_REQUEST_RE = Regex(
        "^(?:" +
            "(?:kannst|koenntest|wuerdest|magst) du (?:mir )?$DE_ADVERBS" +
            "(?:nachschauen|schauen|nachsehen|sehen|nachgucken|gucken|pruefen|checken|sagen|zeigen|vorlesen|auflisten|nennen|herausfinden|suchen|nachfragen)\\b" +
            "|(?:schau|schaue|guck|gucke|sieh) $DE_ADVERBS(?:nach\\b|in\\b|im\\b|ins\\b|auf\\b|aufs\\b|bei\\b|beim\\b|unter\\b|ob\\b|was\\b|wann\\b|wo\\b|wer\\b|wie\\b|welche)" +
            "|(?:nachschauen|nachsehen|nachgucken)\\b" +
            "|(?:pruef|pruefe|check|checke) $DE_ADVERBS(?:ob\\b|wann\\b|wo\\b|was\\b|wer\\b|wie\\b|welche|mein\\w*\\b|den\\b|die\\b|das\\b)" +
            "|(?:sag|sage|zeig|zeige|nenne|nenn|lies|liste) (?:mir )?$DE_ADVERBS(?!ab\\b)" +
            "|gib (?:mir )?$DE_ADVERBS(?:bescheid|auskunft|einen? (?:kurzen? )?(?:ueberblick|uebersicht))" +
            "|(?:find|finde) (?:mir )?$DE_ADVERBS(?:heraus)\\b" +
            "|(?:such|suche) (?:mir )?$DE_ADVERBS(?:nach\\b|heraus\\b|raus\\b)" +
            "|ich (?:wollte|moechte|wuerde|wuesste) (?:dich )?(?:gerne? |mal |kurz |eben )*(?:wissen|fragen)? ?ob\\b" +
            ")",
    )

    private const val EN_ADVERBS = "(?:please |just |quickly |in parallel |on the side )*"

    private val EN_LOOKUP_REQUEST_RE = Regex(
        "^(?:(?:(?:can|could|would|will) you $EN_ADVERBS)?" +
            "(?:look up|check|tell me|show me|read me|list|find out|let me know|see if|see what|see when|see where|see who)\\b" +
            "|i (?:would like|want|wanted|just wanted) to (?:know|ask) (?:if|whether)\\b)",
    )

    private val EMBEDDED_LOOKUP_RE = Regex(
        "\\b(?:(?:schau|schaue|guck|gucke|sieh) ${DE_ADVERBS}nach|nach(?:zu)?(?:schauen|sehen|gucken)|look up)\\b",
    )

    private val FOLLOW_UP_PROMPT_RE = Regex(
        "\\b(?:soll ich|moechtest du dass ich|willst du dass ich|darf ich|" +
            "kannst du (?:mir )?(?:bitte )?(?:bestaetigen|sagen welch)|bitte bestaetig\\w*|bitte gib (?:mir )?bescheid|" +
            "sag (?:mir )?(?:bitte )?bescheid (?:ob|welch|wie|falls|wenn)|" +
            "wie soll ich (?:weiter|fortfahren|vorgehen)|welch(?:e|en|er|es) (?:davon )?meinst du|" +
            "should i|shall i|would you like me to|do you want me to|please confirm|" +
            "let me know (?:if you want|whether i should|how you would like|which\\b)|" +
            "how would you like (?:me )?to proceed|waiting for your (?:confirmation|approval|input|reply))\\b",
    )

    private val ACTIVE_RUN_STATUSES = setOf(
        "preparing",
        "queued",
        "starting",
        "running",
        "in_progress",
        "pending",
    )

    private val NON_SUCCESS_STATUSES = setOf(
        "failed",
        "cancelled",
        "canceled",
        "interrupted",
        "rolled_back",
        "stopped",
        "error",
        "waiting",
        "aborted",
        "timed_out",
        "timeout",
    )

    private val BAD_ITEM_STATUSES = setOf(
        "pending",
        "running",
        "waiting",
        "in_progress",
        "failed",
        "error",
        "cancelled",
        "canceled",
        "interrupted",
        "rolled_back",
        "stopped",
        "aborted",
        "incomplete",
        "partial",
    )

    private val DISQUALIFYING_ITEM_TYPES = setOf(
        "user_input_request",
        "user_input",
        "approval_request",
        "approval_response",
        "permission_request",
        "proposed_plan",
        "plan",
        "secret_request",
        "link_request",
        "handoff_request",
        "thread_handoff",
        "feedback_request",
        "error",
        "run_interrupt_request",
        "run_interrupt_result",
        "fork",
        "thread_created",
    )

    private val LOOKUP_MUTATION_ITEM_TYPES = setOf(
        "file_change",
        "file_edit",
        "file_write",
        "patch",
    )

    private val CLOSED_PR_STATES = setOf("merged", "closed")
    private val INACTIVE_TITLE_STATUSES = setOf("completed", "idle", "none", "failed", "cancelled", "canceled")

    fun eligible(message: String, mode: String): Boolean = when (mode) {
        "off" -> false
        "all" -> message.trimUnicode().isNotEmpty()
        "lookups" -> isQuickLookup(message)
        else -> false
    }

    fun inspect(snapshot: JSONObject, run: String, mode: String): Decision {
        if (mode != "lookups" && mode != "all") return Decision.KEEP
        val runId = run.trim()
        if (runId.isEmpty()) return Decision.KEEP

        val t = snapshot.optJSONObject("thread") ?: return Decision.KEEP
        if (t.optNonBlankString("threadId") == null) return Decision.KEEP
        val threadStatus = t.optNonBlankString("status") ?: return Decision.KEEP

        // Never settle main threads, already-settled threads, user-curated threads, or child/PR/waiting threads.
        if (t.isMainThread() ||
            t.flag("settled") || t.flag("settledAt") ||
            t.flag("archived") || t.flag("archivedAt") || t.flag("deletedAt") ||
            t.flag("pinned") || t.flag("pinnedAt") ||
            t.flag("snoozed") || t.flag("snoozedUntil") || t.flag("snoozedAt") ||
            t.flag("autoSettleDisabled") || t.flag("autoSettleDisabledAt") ||
            t.hasNonNull("parentThreadId") || t.hasNonNull("delegatedFrom") || t.hasNonNull("workflowRun") ||
            t.optNonBlankString("relationshipToParent") != null ||
            t.hasNonNull("linkedPullRequest") ||
            t.invalidOrPositiveCount("openPullRequestCount") ||
            t.hasDisqualifyingPullRequests() ||
            t.invalidOrPositiveCount("pendingRequestCount") ||
            t.hasNonNull("pendingRequest") || t.nonEmptyOrInvalidArray("pendingRequests") ||
            t.flag("hasActionableProposedPlan") ||
            t.optStringOrNull("interactionMode") == "plan" ||
            t.flag("blockedOnThreadWait") ||
            t.invalidOrPositiveCount("pendingGuestMessageCount") ||
            t.invalidOrPositiveCount("queuedCount") ||
            snapshot.nonEmptyOrInvalidArray("queuedMessages") ||
            t.nonEmptyOrInvalidArray("queuedMessages") ||
            t.hasDisqualifyingRunCount() ||
            (t.hasNonNull("activeRunId") && t.optStringOrNull("activeRunId") != runId) ||
            (t.hasNonNull("latestRunId") && t.optStringOrNull("latestRunId") != runId) ||
            t.hasNonNull("lastError")
        ) {
            return Decision.KEEP
        }

        val runs = snapshot.objectArrayOrNull("recentRuns") ?: return Decision.KEEP
        var targetRun: JSONObject? = null
        for (r in runs) {
            val rId = r.optNonBlankString("runId") ?: return Decision.KEEP
            if (rId != runId) return Decision.KEEP
            if (r.hasNonNull("error") || r.hasNonNull("lastError")) return Decision.KEEP
            targetRun = r
        }

        val targetRunStatus = if (targetRun != null) {
            targetRun.optNonBlankString("status") ?: return Decision.KEEP
        } else {
            null
        }
        if (threadStatus in NON_SUCCESS_STATUSES ||
            (targetRunStatus != null && targetRunStatus in NON_SUCCESS_STATUSES)
        ) {
            return Decision.KEEP
        }

        val items = snapshot.objectArrayOrNull("items") ?: return Decision.KEEP
        val userMessageKeys = HashSet<String>()
        var unkeyedUserMessages = 0
        var hasUserPrompt = false

        for (item in items) {
            if (item.hasNonNull("runId") && item.optStringOrNull("runId") != runId) return Decision.KEEP
            val type = item.optNonBlankString("type") ?: return Decision.KEEP
            if (type in DISQUALIFYING_ITEM_TYPES) return Decision.KEEP
            if (mode == "lookups" && type in LOOKUP_MUTATION_ITEM_TYPES) return Decision.KEEP
            if (item.hasNonNull("error")) return Decision.KEEP

            if (type == "user_message") {
                hasUserPrompt = true
                val id = item.optNonBlankString("itemId")
                val pos = item.optPosition()
                when {
                    id != null -> userMessageKeys.add("id:$id")
                    pos != null -> userMessageKeys.add("pos:$pos")
                    else -> unkeyedUserMessages += 1
                }
                if (userMessageKeys.size + unkeyedUserMessages > 1) return Decision.KEEP
            }
        }

        if (t.optStringOrNull("activeRunId") == runId ||
            threadStatus in ACTIVE_RUN_STATUSES ||
            (targetRunStatus != null && targetRunStatus in ACTIVE_RUN_STATUSES) ||
            (threadStatus == "idle" && !t.hasNonNull("latestRunId") && targetRun == null) ||
            t.isTitleRegenerating()
        ) {
            return Decision.WAIT
        }

        if (t.nonEmptyOrInvalidArray("pendingBackgroundTasks") ||
            t.invalidOrPositiveCount("runningSubagentCount")
        ) {
            return Decision.KEEP
        }

        if (t.hasNonNull("activeRunId") || threadStatus != "completed") return Decision.KEEP
        if (t.optStringOrNull("latestRunId") != runId && targetRun == null) return Decision.KEEP
        if (targetRun != null) {
            if (targetRunStatus != "completed") return Decision.KEEP
            if (targetRun.has("completedAt") && targetRun.optNonBlankString("completedAt") == null) {
                return Decision.KEEP
            }
        }

        for (item in items) {
            if (item.hasNonNull("status")) {
                val itemStatus = item.optNonBlankString("status") ?: return Decision.KEEP
                if (itemStatus in BAD_ITEM_STATUSES) return Decision.KEEP
            }
        }

        val answer = latestAssistantMessage(items, runId)
        if (answer != null) {
            if (answer.flag("textTruncated")) return Decision.NEED_MESSAGES
            val text = answer.optStringOrNull("text")
            if (text == null || text.trimUnicode().isEmpty() || needsHumanFollowUp(text)) {
                return Decision.KEEP
            }
            return Decision.READY
        }

        val itemCount = if (t.hasNonNull("itemCount")) {
            t.optFiniteInt("itemCount")?.takeIf { it >= 0 } ?: return Decision.KEEP
        } else {
            null
        }
        val hasMorePages = snapshot.flag("hasMore") ||
            snapshot.hasNonNull("earlierPosition") ||
            snapshot.hasNonNull("nextPosition") ||
            (itemCount != null && itemCount > items.size) ||
            (items.isNotEmpty() && !hasUserPrompt)
        return if (hasMorePages) Decision.NEED_MESSAGES else Decision.KEEP
    }

    internal fun isQuickLookup(message: String): Boolean {
        val trimmed = message.trimUnicode()
        if (trimmed.isEmpty()) return false

        val lines = trimmed.split(LINE_SPLIT_RE).map { it.trimUnicode() }.filter { it.isNotEmpty() }
        if (lines.size > 2 || LIST_LINE_RE.containsMatchIn(trimmed)) return false

        val collapsed = trimmed.replace(WHITESPACE_RE, " ")
        if (collapsed.length < 4 || collapsed.length > 220) return false
        if (CODE_OR_FLAG_RE.containsMatchIn(collapsed) || URL_RE.containsMatchIn(collapsed)) return false
        if (FILE_OR_PATH_RE.containsMatchIn(collapsed)) return false

        val body = stripOralPrefixes(collapsed)
        if (body.isEmpty()) return false

        if (body.count { it == '?' } > 1) return false
        val withoutEndPunct = body.replace(END_PUNCT_RE, "")
        if (hasMultipleSentences(withoutEndPunct)) return false

        val clean = normalize(body)
        if (clean.isEmpty()) return false
        val tokens = clean.split(' ').filter { it.isNotEmpty() }
        if (tokens.size < 2 || tokens.size > 30) return false

        if (MULTI_ACTION_RE.containsMatchIn(clean) ||
            FIRST_THEN_RE.containsMatchIn(clean) ||
            CHAINED_VERB_RE.containsMatchIn(clean) ||
            CHAINED_QUESTION_RE.containsMatchIn(clean) ||
            CONDITIONAL_MUTATION_RE.containsMatchIn(clean) ||
            OPEN_ENDED_RE.containsMatchIn(clean) ||
            DE_MUTATION_VERBS_RE.containsMatchIn(clean) ||
            DE_SEPARABLE_MUTATION_RE.any { it.containsMatchIn(clean) } ||
            EN_MUTATION_VERBS_RE.containsMatchIn(clean) ||
            EN_CONTEXTUAL_MUTATION_RE.containsMatchIn(clean) ||
            CODING_OR_DEEP_WORK_RE.containsMatchIn(clean)
        ) {
            return false
        }

        val core = clean.replace(POLITE_LEAD_RE, "")
            .replace(CORE_KNOW_INTRO_RE, "")
            .replace(POLITE_LEAD_RE, "")
        if (DIRECT_QUESTION_STARTER_RE.containsMatchIn(core) ||
            DE_LOOKUP_REQUEST_RE.containsMatchIn(core) ||
            EN_LOOKUP_REQUEST_RE.containsMatchIn(core)
        ) {
            return true
        }

        if (EMBEDDED_LOOKUP_RE.containsMatchIn(core) && tokens.size <= 24) return true
        if (body.endsWith("?") && tokens.size <= 18) return true
        return false
    }

    internal fun needsHumanFollowUp(text: String): Boolean {
        val trimmed = text.trimUnicode()
        if (trimmed.isEmpty()) return true
        val tail = trimmed.replace(TRAILING_MD_RE, "")
        if (tail.endsWith("?")) return true

        val blocks = trimmed.split(PARAGRAPH_SPLIT_RE)
        val lastBlock = blocks.lastOrNull()?.takeIf { it.isNotEmpty() } ?: trimmed
        val slice = if (lastBlock.length <= 320) {
            lastBlock
        } else {
            var start = lastBlock.length - 320
            if (start > 0 && Character.isLowSurrogate(lastBlock[start])) start += 1
            lastBlock.substring(start)
        }
        val closing = normalize(slice)
        return FOLLOW_UP_PROMPT_RE.containsMatchIn(closing)
    }

    internal fun normalize(text: String): String {
        val nfc = Normalizer.normalize(text, Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)
            .replace("ä", "ae")
            .replace("ö", "oe")
            .replace("ü", "ue")
            .replace("ß", "ss")
        val nfkd = Normalizer.normalize(nfc, Normalizer.Form.NFKD)
        return nfkd.replace(COMBINING_MARKS_RE, "")
            .replace(NON_ALNUM_RE, " ")
            .trim()
    }

    private fun stripOralPrefixes(input: String): String {
        var current = input.trimUnicode()
        repeat(8) {
            val before = current
            current = current.replace(LEAD_IN_RE, "").trimUnicode()
            current = current.replace(QUESTION_INTRO_RE, "").trimUnicode()
            current = current.replace(SIDE_TASK_PREFIX_RE, "").trimUnicode()
            current = current.replace(PROJECT_PREFIX_RE, "").trimUnicode()
            if (current == before || current.isEmpty()) return current
        }
        return current
    }

    private fun hasMultipleSentences(text: String): Boolean {
        for (match in MID_SENTENCE_PUNCT_RE.findAll(text)) {
            val idx = match.range.first
            if (text[idx] != '.') return true
            // Allow 1- or 2-digit German date ordinals such as "am 5. Mai" or "am 18. Dezember".
            val oneDigit = idx >= 1 && text[idx - 1] in '0'..'9' &&
                (idx - 1 == 0 || !isWordChar(text[idx - 2]))
            val twoDigits = idx >= 2 && text[idx - 1] in '0'..'9' && text[idx - 2] in '0'..'9' &&
                (idx - 2 == 0 || !isWordChar(text[idx - 3]))
            if (!oneDigit && !twoDigits) return true
        }
        return false
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    private fun latestAssistantMessage(items: List<JSONObject>, runId: String): JSONObject? {
        val candidates = items.filter { item ->
            item.optStringOrNull("type") == "assistant_message" &&
                (!item.hasNonNull("runId") || item.optStringOrNull("runId") == runId)
        }
        if (candidates.isEmpty()) return null

        var maxPos: Long? = null
        for (item in candidates) {
            val pos = item.optPosition() ?: continue
            if (maxPos == null || pos > maxPos) maxPos = pos
        }

        var latest: JSONObject? = null
        for (item in candidates) {
            val pos = item.optPosition()
            if (maxPos != null && pos != null && pos < maxPos) continue
            val current = latest
            if (current == null || !item.flag("textTruncated") || current.flag("textTruncated")) {
                latest = item
            }
        }
        return latest
    }

    private fun String.trimUnicode(): String =
        trim { it.isWhitespace() || it == '\u00A0' || it == '\uFEFF' }

    private fun JSONObject.hasNonNull(key: String): Boolean {
        val v = opt(key)
        return v != null && v !== JSONObject.NULL && v != JSONObject.NULL
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        opt(key) as? String

    private fun JSONObject.optNonBlankString(key: String): String? =
        (opt(key) as? String)?.takeIf { it.trimUnicode().isNotEmpty() }

    private fun JSONObject.flag(key: String): Boolean {
        val v = opt(key)
        return when {
            v == null || v === JSONObject.NULL || v == JSONObject.NULL -> false
            v is Boolean -> v
            v is String -> v.trimUnicode().isNotEmpty() && !v.trimUnicode().equals("false", ignoreCase = true)
            v is Number -> v.toDouble().let { !it.isNaN() && it != 0.0 }
            else -> true
        }
    }

    private fun JSONObject.optFiniteDouble(key: String): Double? {
        val n = (opt(key) as? Number)?.toDouble() ?: return null
        return if (n.isFinite()) n else null
    }

    private fun JSONObject.optFiniteInt(key: String): Int? {
        val d = optFiniteDouble(key) ?: return null
        if (d % 1.0 != 0.0 || d < Int.MIN_VALUE || d > Int.MAX_VALUE) return null
        return d.toInt()
    }

    private fun JSONObject.optPosition(): Long? {
        val d = optFiniteDouble("position") ?: return null
        if (d % 1.0 != 0.0 || d < Long.MIN_VALUE.toDouble() || d > Long.MAX_VALUE.toDouble()) return null
        return d.toLong()
    }

    private fun JSONObject.invalidOrPositiveCount(key: String): Boolean {
        if (!hasNonNull(key)) return false
        val d = optFiniteDouble(key) ?: return true
        return d < 0.0 || d > 0.0
    }

    private fun JSONObject.hasDisqualifyingRunCount(): Boolean {
        if (!hasNonNull("runCount")) return false
        val count = optFiniteInt("runCount") ?: return true
        return count < 0 || count > 1
    }

    private fun JSONObject.nonEmptyOrInvalidArray(key: String): Boolean {
        if (!hasNonNull(key)) return false
        val arr = opt(key) as? JSONArray ?: return true
        return arr.length() > 0
    }

    private fun JSONObject.objectArrayOrNull(key: String): List<JSONObject>? {
        if (!hasNonNull(key)) return emptyList()
        val arr = opt(key) as? JSONArray ?: return null
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.opt(i) as? JSONObject ?: return null
            out.add(item)
        }
        return out
    }

    private fun JSONObject.hasDisqualifyingPullRequests(): Boolean {
        if (!hasNonNull("pullRequests")) return false
        val prs = objectArrayOrNull("pullRequests") ?: return true
        return prs.any { pr ->
            pr.flag("watching") || pr.optStringOrNull("state") !in CLOSED_PR_STATES
        }
    }

    private fun JSONObject.isTitleRegenerating(): Boolean {
        if (!hasNonNull("titleRegeneration")) return false
        val v = opt("titleRegeneration")
        if (v is Boolean) return v
        if (v is JSONObject) {
            val status = v.optNonBlankString("status") ?: return true
            return status !in INACTIVE_TITLE_STATUSES
        }
        return flag("titleRegeneration")
    }

    private fun JSONObject.isMainThread(): Boolean {
        if (flag("main") || flag("isMain")) return true
        val title = optStringOrNull("title")?.trimUnicode() ?: return false
        return listOf("Purple Prompt", "T3 Talk").any { name ->
            title.equals(name, ignoreCase = true) || title.startsWith("$name · ", ignoreCase = true)
        }
    }
}
