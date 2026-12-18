package dev.t3talk.direct

import dev.t3talk.direct.SettlePolicy.Decision
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.Normalizer

class SettlePolicyTest {

    @Test
    fun eligibleRecognizesGermanAndEnglishReadOnlyLookupsIncludingCalendars() {
        val lookups = listOf(
            "was steht heute in meinem Kalender?",
            "Was steht am 18. Dezember in meinem Kalender?",
            "Was steht am 5. Mai in meinem Kalender?",
            "Was steht heute und morgen in meinem Kalender?",
            "Ist mein Kalender morgen Nachmittag frei?",
            "Welche Kalender habe ich?",
            "Steht am Freitag schon ein Termin im Kalender?",
            "schau bitte nach, ob eine neue E-Mail da ist",
            "Schau mal kurz nach meinen Terminen für morgen.",
            "Guck bitte nach, wann der nächste Zug fährt",
            "Sieh bitte in meiner Einkaufsliste nach",
            "Kannst du kurz nachschauen, wie mein Kontostand ist?",
            "Wie wird das Wetter heute Nachmittag?",
            "Welche ungelesenen Nachrichten habe ich?",
            "Habe ich morgen früh schon etwas vor?",
            "Sag mir bitte kurz, wann das Paket kommt.",
            "Lies mir bitte die letzte Nachricht vor",
            "Prüf kurz meinen Kalender für Freitag",
            "An welcher Stelle steht das auf meiner Liste?",
            "Hey T3, kurze Frage: Was steht heute an?",
            "T3, was steht morgen in meinem Kalender?",
            "Purple Prompt: Welche Termine habe ich heute?",
            "Im Projekt Personal Assistant: Schau bitte nach meinen heutigen Terminen",
            "Für das Projekt Personal Assistant: Was steht morgen im Kalender?",
            "What's on my calendar today?",
            "What's on my schedule tomorrow morning?",
            "Is my afternoon clear?",
            "Is my calendar free on Friday?",
            "Do I have any meetings on my calendar tomorrow?",
            "Can you check if I have any unread emails?",
            "Please look up my next dentist appointment",
            "Where is my recent package order?",
            "Which book did I borrow last week?",
        )

        for (sample in lookups) {
            assertTrue("Expected eligible=true for: $sample", SettlePolicy.eligible(sample, "lookups"))
            val decomposed = Normalizer.normalize(sample, Normalizer.Form.NFD)
            assertTrue("Expected NFD eligible=true for: $sample", SettlePolicy.eligible(decomposed, "lookups"))
        }
    }

    @Test
    fun eligibleHandlesOralFillerLeadInsAndSideTaskCuesWithoutAllowingMutations() {
        val allowedOralSideTasks = listOf(
            "Gut, was habe ich morgen für Termine?",
            "Ähm, also, was habe ich morgen für Termine?",
            "Mhm, genau, schau mal kurz nach meinen Terminen für morgen.",
            "Ach so, na gut, wie wird das Wetter heute?",
            "Alles klar, danke! Welche ungelesenen E-Mails habe ich?",
            "Prima, ich wollte gerne wissen: Wann fährt mein Zug?",
            "Ich möchte wissen, was morgen im Kalender steht.",
            "Ich möchte wissen, ob morgen etwas im Kalender steht.",
            "I would like to know what is on my calendar tomorrow",
            "I would like to know if my calendar is clear tomorrow",
            "Nebenbei: Gut, was habe ich morgen für Termine?",
            "Mal kurz nebenbei, habe ich ungelesene E-Mails?",
            "Parallel dazu: Wie wird das Wetter morgen?",
            "Unabhängig davon: Wann fährt der nächste Zug?",
            "Bitte in einem neuen Thread: Was steht morgen im Kalender?",
            "Mach mal einen neuen Thread auf: Was steht morgen im Kalender?",
            "Starte bitte einen separaten Auftrag: Welche Termine stehen heute an?",
            "Im Projekt Personal Assistant, nebenbei: Was steht heute in meinem Kalender?",
            "Kannst du bitte nebenbei kurz nachschauen, was heute im Kalender steht?",
            "Schau bitte nebenbei nach meinen Terminen für morgen.",
            "As a side task, what's on my calendar today?",
            "In a separate thread: do I have any unread emails?",
            "Can you check in parallel if my afternoon is clear?",
        )

        for (sample in allowedOralSideTasks) {
            assertTrue("Expected oral lookup eligible=true for: $sample", SettlePolicy.eligible(sample, "lookups"))
        }

        val rejectedWithFillersOrCues = listOf(
            "Gut, trag bitte morgen um 10 Uhr Zahnarzt in meinen Kalender ein.",
            "Ähm, ach so, lösche bitte den Entwurf im Postfach.",
            "Also, fix bitte den Login-Bug im Backend.",
            "Nebenbei: Erstelle bitte einen neuen Kalendereintrag für Freitag.",
            "Bitte in einem neuen Thread: Implementiere den neuen Endpunkt.",
            "Mach mal einen neuen Thread auf.",
            "Mach mal einen neuen Thread auf: Schick eine E-Mail an Anna.",
            "Mhm, schau in meinen Kalender und trag danach Mittagessen ein.",
            "Gut, was habe ich morgen für Termine? Und wie wird das Wetter?",
        )

        for (sample in rejectedWithFillersOrCues) {
            assertFalse("Expected oral non-lookup eligible=false for: $sample", SettlePolicy.eligible(sample, "lookups"))
        }
    }

    @Test
    fun eligibleRejectsMutationsCodingAndMultiRequestsInLookupsMode() {
        val nonLookups = listOf(
            "",
            "   ",
            "Hi",
            "Trag bitte morgen um 10 Uhr Zahnarzt in meinen Kalender ein.",
            "Kannst du für Freitag ein neues Meeting erstellen?",
            "Schick bitte eine E-Mail an Anna, dass ich später komme.",
            "Lösche bitte den Entwurf im Postfach.",
            "Verschieb meinen Termin von 10 auf 11 Uhr.",
            "Sag den Termin morgen bitte ab.",
            "Teile meinen Kalender mit Anna.",
            "Synchronisiere bitte meinen Kalender.",
            "Schalte das Licht im Wohnzimmer aus.",
            "Stell bitte einen Wecker auf 7 Uhr.",
            "Kannst du einen Timer auf 10 Minuten stellen?",
            "Spiel bitte das Album ab.",
            "Füg Hafermilch auf die Einkaufsliste hinzu.",
            "Falls morgen Regen gemeldet ist, sag das Treffen ab.",
            "Please schedule a call tomorrow at 2pm",
            "Can you book a table for two tonight?",
            "Order more coffee beans please",
            "Clear my drafts folder",
            "Send a reply thanking them",
            "Add dentist appointment to my calendar tomorrow",
            "Please sync my calendar",
            "Prüfe bitte die Tests in Purple Prompt",
            "Fix bitte den Login-Bug im Backend",
            "Implementiere den neuen Endpunkt für die Suche",
            "Kannst du server/src/t3.ts refaktorieren?",
            "Was steht in android/app/build.gradle.kts?",
            "Schau bitte nach, warum der Unit-Test fehlschlägt",
            "Warum schlägt der Login-Check fehl?",
            "Warum baut Gradle gerade nicht?",
            "Kannst du git status prüfen?",
            "Erstelle einen Pull Request und merge den Branch",
            "Run the test suite and check the pipeline",
            "Was macht `AutoSettler` in `settle.ts`?",
            "Prüfe https://example.com/calendar",
            "Schau mal mit --verbose nach",
            "Was steht heute in meinem Kalender und trag danach Mittagessen ein?",
            "Schau in meinen Kalender und lies mir danach meine E-Mails vor",
            "Schau in meinen Kalender und schau in meine E-Mails",
            "Check my calendar and tell me the weather",
            "Was steht heute im Kalender? Und wie wird das Wetter am Wochenende?",
            "Was steht heute im Kalender und wie wird das Wetter morgen?",
            "Was steht heute im Kalender und habe ich ungelesene E-Mails?",
            "What's on my calendar today and what's the weather tomorrow?",
            "What's on my calendar today and do I have any unread emails?",
            "Schau in meinen Kalender. Lies mir meine Nachrichten vor.",
            "Schau in meinen Kalender!\n- Punkt eins\n- Punkt zwei",
            "Zeile eins\nZeile zwei\nZeile drei",
            "Wie soll ich diese Funktion am besten strukturieren?",
            "Was soll ich morgen anziehen?",
            "How should we organize this project?",
            "Erkläre mir ausführlich, wie WebRTC funktioniert.",
            "Explain how OAuth PKCE works",
            "Was steht heute an " + "sehr langer Zusatztext ".repeat(12),
        )

        for (sample in nonLookups) {
            assertFalse("Expected eligible=false for: $sample", SettlePolicy.eligible(sample, "lookups"))
        }
    }

    @Test
    fun eligibleHonorsOffAllAndInvalidModes() {
        assertFalse(SettlePolicy.eligible("Was steht heute in meinem Kalender?", "off"))
        assertFalse(SettlePolicy.eligible("Was steht heute in meinem Kalender?", ""))
        assertFalse(SettlePolicy.eligible("Was steht heute in meinem Kalender?", "unknown"))
        assertFalse(SettlePolicy.eligible("Was steht heute in meinem Kalender?", "LOOKUPS"))

        assertTrue(SettlePolicy.eligible("Fix bitte den Login-Bug in server/src/t3.ts", "all"))
        assertTrue(SettlePolicy.eligible("Trag morgen Zahnarzt ein und schick eine Mail", "all"))
        assertFalse(SettlePolicy.eligible("", "all"))
        assertFalse(SettlePolicy.eligible("   \n\t\u00A0 ", "all"))
    }

    @Test
    fun inspectReturnsReadyForCleanSingleRunCompletedLookup() {
        val snap = completedSnapshot(
            threadId = "thread-1",
            runId = "run-1",
            answer = "Heute stehen um 10:00 Uhr Team-Sync und um 15:00 Uhr Einkauf im Kalender.",
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(snap, "run-1", "lookups"))
        assertEquals(Decision.READY, SettlePolicy.inspect(snap, "run-1", "all"))

        // Quoted question titles or polite non-question sign-offs must not prevent settling.
        val quotedTitle = completedSnapshot(
            answer = """Um 12:30 Uhr steht der Eintrag "Lunch?" im Kalender.""",
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(quotedTitle, "run-1", "lookups"))

        val politeSignOffDe = completedSnapshot(
            answer = "Heute stehen keine Termine an. Wenn du sonst noch etwas brauchst, sag Bescheid.",
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(politeSignOffDe, "run-1", "lookups"))

        val politeSignOffEn = completedSnapshot(
            answer = "You have no meetings tomorrow. Let me know if you need anything else.",
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(politeSignOffEn, "run-1", "lookups"))

        // Minimal recentRuns summary without explicit completedAt field (as returned by some T3 views).
        val withoutCompletedAtKey = completedSnapshot(
            recentRuns = JSONArray().put(
                JSONObject()
                    .put("runId", "run-1")
                    .put("model", "gpt-5.4")
                    .put("status", "completed"),
            ),
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(withoutCompletedAtKey, "run-1", "lookups"))

        // Closed/merged unwatched historical PR metadata with 0 open PRs does not block when linkedPullRequest is null.
        val closedPr = completedSnapshot(
            threadOverrides = mapOf(
                "openPullRequestCount" to 0,
                "pullRequests" to JSONArray().put(
                    JSONObject().put("state", "merged").put("watching", false),
                ),
            ),
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(closedPr, "run-1", "all"))
    }

    @Test
    fun inspectReturnsWaitWhileRunOrTitleRegenerationIsOngoing() {
        for (liveStatus in listOf("preparing", "queued", "starting", "running")) {
            val activeSnap = JSONObject()
                .put(
                    "thread",
                    JSONObject()
                        .put("threadId", "t-live")
                        .put("status", liveStatus)
                        .put("activeRunId", "r-1")
                        .put("latestRunId", "r-1")
                        .put("runCount", 1)
                        .put("pendingRequestCount", 0),
                )
                .put(
                    "recentRuns",
                    JSONArray().put(
                        JSONObject()
                            .put("runId", "r-1")
                            .put("status", liveStatus)
                            .put("completedAt", JSONObject.NULL),
                    ),
                )
                .put("items", JSONArray())
            assertEquals("Status $liveStatus should WAIT", Decision.WAIT, SettlePolicy.inspect(activeSnap, "r-1", "lookups"))
        }

        // Newly launched thread briefly visible as idle before initial run attaches.
        val newlySpawnedIdle = JSONObject()
            .put(
                "thread",
                JSONObject()
                    .put("threadId", "t-idle")
                    .put("status", "idle")
                    .put("activeRunId", JSONObject.NULL)
                    .put("latestRunId", JSONObject.NULL)
                    .put("runCount", 0),
            )
            .put("recentRuns", JSONArray())
            .put("items", JSONArray())
        assertEquals(Decision.WAIT, SettlePolicy.inspect(newlySpawnedIdle, "r-1", "lookups"))

        // Run completed, but title regeneration is still running.
        val titleRunning = completedSnapshot(
            threadOverrides = mapOf("titleRegeneration" to JSONObject().put("status", "running")),
        )
        assertEquals(Decision.WAIT, SettlePolicy.inspect(titleRunning, "run-1", "lookups"))

        val titleBoolTrue = completedSnapshot(
            threadOverrides = mapOf("titleRegeneration" to true),
        )
        assertEquals(Decision.WAIT, SettlePolicy.inspect(titleBoolTrue, "run-1", "lookups"))

        // Completed titleRegeneration object no longer blocks settlement.
        val titleDone = completedSnapshot(
            threadOverrides = mapOf("titleRegeneration" to JSONObject().put("status", "completed")),
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(titleDone, "run-1", "lookups"))
    }

    @Test
    fun inspectRequestsMessagesWhenTruncatedOrClippedAndReevaluatesMergedItems() {
        // 1. Truncated assistant_message in activity -> NEED_MESSAGES, then READY once full message is added.
        val truncatedActivity = completedSnapshot(
            threadId = "t-trunc",
            runId = "r-trunc",
            items = JSONArray()
                .put(
                    JSONObject()
                        .put("position", 2)
                        .put("itemId", "msg-final")
                        .put("type", "assistant_message")
                        .put("status", "completed")
                        .put("runId", "r-trunc")
                        .put("text", "Heute stehen mehrere Termine im Kalender...")
                        .put("textTruncated", true),
                )
                .put(
                    JSONObject()
                        .put("position", 1)
                        .put("itemId", "msg-intro")
                        .put("type", "assistant_message")
                        .put("status", "completed")
                        .put("runId", "r-trunc")
                        .put("text", "Ich prüfe kurz deinen Kalender.")
                        .put("textTruncated", false),
                )
                .put(
                    JSONObject()
                        .put("position", 0)
                        .put("itemId", "msg-user")
                        .put("type", "user_message")
                        .put("status", "completed")
                        .put("runId", "r-trunc")
                        .put("text", "Was steht heute an?"),
                ),
        )
        assertEquals(Decision.NEED_MESSAGES, SettlePolicy.inspect(truncatedActivity, "r-trunc", "lookups"))

        // Caller appends full untruncated assistant_message from view="messages" into items.
        truncatedActivity.getJSONArray("items").put(
            JSONObject()
                .put("position", 2)
                .put("itemId", "msg-final")
                .put("type", "assistant_message")
                .put("status", "completed")
                .put("runId", "r-trunc")
                .put("text", "Heute stehen mehrere Termine im Kalender: 10:00 Standup und 14:00 Zahnarzt.")
                .put("textTruncated", false),
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(truncatedActivity, "r-trunc", "lookups"))

        // 2. Truncated message whose full text ends with a follow-up question -> KEEP after merge (even if prepended without position).
        val hiddenQuestionSnap = completedSnapshot(
            threadId = "t-hidden-q",
            runId = "r-hq",
            items = JSONArray()
                .put(
                    JSONObject()
                        .put("position", 0)
                        .put("type", "user_message")
                        .put("status", "completed")
                        .put("runId", "r-hq")
                        .put("text", "Prüf meinen Kalender"),
                )
                .put(
                    JSONObject()
                        .put("position", 1)
                        .put("type", "assistant_message")
                        .put("status", "completed")
                        .put("runId", "r-hq")
                        .put("text", "Ich habe deinen privaten und geschäftlichen Kalender gefunden...")
                        .put("textTruncated", true),
                ),
        )
        assertEquals(Decision.NEED_MESSAGES, SettlePolicy.inspect(hiddenQuestionSnap, "r-hq", "lookups"))

        val prependedItems = JSONArray()
            .put(
                JSONObject()
                    .put("type", "assistant_message")
                    .put("status", "completed")
                    .put("runId", "r-hq")
                    .put("text", "Ich habe deinen privaten und geschäftlichen Kalender gefunden. Welchen davon meinst du?"),
            )
        val oldItems = hiddenQuestionSnap.getJSONArray("items")
        for (i in 0 until oldItems.length()) prependedItems.put(oldItems.getJSONObject(i))
        hiddenQuestionSnap.put("items", prependedItems)
        assertEquals(Decision.KEEP, SettlePolicy.inspect(hiddenQuestionSnap, "r-hq", "lookups"))

        // 3. Activity page contains only tool items with earlierPosition cursor -> NEED_MESSAGES, then READY once message added.
        val toolOnlyActivity = completedSnapshot(
            threadId = "t-tools",
            runId = "r-tools",
            items = JSONArray()
                .put(
                    JSONObject()
                        .put("position", 4)
                        .put("type", "mcp_tool_call")
                        .put("status", "completed")
                        .put("runId", "r-tools"),
                ),
            extraTopLevel = mapOf("earlierPosition" to 2),
        )
        assertEquals(Decision.NEED_MESSAGES, SettlePolicy.inspect(toolOnlyActivity, "r-tools", "lookups"))

        toolOnlyActivity.getJSONArray("items").put(
            JSONObject()
                .put("position", 5)
                .put("type", "assistant_message")
                .put("status", "completed")
                .put("runId", "r-tools")
                .put("text", "Dein nächster Zug fährt um 16:42 Uhr auf Gleis 4.")
                .put("textTruncated", false),
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(toolOnlyActivity, "r-tools", "lookups"))

        // 4. Direct messages-view reply passed to inspect after NEED_MESSAGES also evaluates cleanly.
        val messagesReply = completedSnapshot(
            threadId = "t-trunc",
            runId = "r-trunc",
            items = JSONArray()
                .put(
                    JSONObject()
                        .put("position", 0)
                        .put("itemId", "msg-user")
                        .put("type", "user_message")
                        .put("status", "completed")
                        .put("runId", "r-trunc")
                        .put("text", "Was steht heute an?"),
                )
                .put(
                    JSONObject()
                        .put("position", 2)
                        .put("itemId", "msg-final")
                        .put("type", "assistant_message")
                        .put("status", "completed")
                        .put("runId", "r-trunc")
                        .put("text", "Heute stehen mehrere Termine im Kalender: 10:00 Standup und 14:00 Zahnarzt.")
                        .put("textTruncated", false),
                ),
        )
        assertEquals(Decision.READY, SettlePolicy.inspect(messagesReply, "r-trunc", "lookups"))
    }

    @Test
    fun inspectAllowsFileChangesOnlyInAllMode() {
        val withFileChange = completedSnapshot(
            threadId = "t-edit",
            runId = "r-edit",
            items = JSONArray()
                .put(JSONObject().put("position", 0).put("type", "user_message").put("status", "completed").put("runId", "r-edit").put("text", "Fix"))
                .put(JSONObject().put("position", 1).put("type", "file_change").put("status", "completed").put("runId", "r-edit"))
                .put(JSONObject().put("position", 2).put("type", "assistant_message").put("status", "completed").put("runId", "r-edit").put("text", "Änderung umgesetzt und verifiziert.")),
        )
        assertEquals(Decision.KEEP, SettlePolicy.inspect(withFileChange, "r-edit", "lookups"))
        assertEquals(Decision.READY, SettlePolicy.inspect(withFileChange, "r-edit", "all"))

        val withFileEdit = completedSnapshot(
            threadId = "t-edit-2",
            runId = "r-edit-2",
            items = JSONArray()
                .put(JSONObject().put("position", 0).put("type", "user_message").put("status", "completed").put("runId", "r-edit-2").put("text", "Fix"))
                .put(JSONObject().put("position", 1).put("type", "file_edit").put("status", "completed").put("runId", "r-edit-2"))
                .put(JSONObject().put("position", 2).put("type", "assistant_message").put("status", "completed").put("runId", "r-edit-2").put("text", "Datei aktualisiert.")),
        )
        assertEquals(Decision.KEEP, SettlePolicy.inspect(withFileEdit, "r-edit-2", "lookups"))
        assertEquals(Decision.READY, SettlePolicy.inspect(withFileEdit, "r-edit-2", "all"))
    }

    @Test
    fun inspectRetainsMainPinnedChangedFollowUpApprovalPartialUnsafeAndFailedThreads() {
        val cases = listOf<Pair<String, JSONObject>>(
            "main thread title" to completedSnapshot(threadOverrides = mapOf("title" to "Purple Prompt · Personal Assistant")),
            "legacy main thread" to completedSnapshot(threadOverrides = mapOf("title" to "T3 Talk · Personal Assistant")),
            "main thread bare title" to completedSnapshot(threadOverrides = mapOf("title" to "Purple Prompt")),
            "main flag true" to completedSnapshot(threadOverrides = mapOf("main" to true)),
            "already settled boolean" to completedSnapshot(threadOverrides = mapOf("settled" to true)),
            "already settled timestamp" to completedSnapshot(threadOverrides = mapOf("settledAt" to "2026-12-17T15:00:06.000Z")),
            "pinned boolean" to completedSnapshot(threadOverrides = mapOf("pinned" to true)),
            "pinnedAt timestamp" to completedSnapshot(threadOverrides = mapOf("pinnedAt" to "2026-12-17T15:00:06.000Z")),
            "archived boolean" to completedSnapshot(threadOverrides = mapOf("archived" to true)),
            "archivedAt timestamp" to completedSnapshot(threadOverrides = mapOf("archivedAt" to "2026-12-17T15:00:06.000Z")),
            "deletedAt timestamp" to completedSnapshot(threadOverrides = mapOf("deletedAt" to "2026-12-17T15:00:06.000Z")),
            "snoozed" to completedSnapshot(threadOverrides = mapOf("snoozed" to true, "snoozedUntil" to "2026-12-18T08:00:00.000Z")),
            "autoSettleDisabled" to completedSnapshot(threadOverrides = mapOf("autoSettleDisabled" to true)),
            "autoSettleDisabledAt" to completedSnapshot(threadOverrides = mapOf("autoSettleDisabledAt" to "2026-12-17T15:00:06.000Z")),
            "subagent parentThreadId" to completedSnapshot(threadOverrides = mapOf("parentThreadId" to "parent-1")),
            "relationshipToParent subagent" to completedSnapshot(threadOverrides = mapOf("relationshipToParent" to "subagent")),
            "relationshipToParent fork" to completedSnapshot(threadOverrides = mapOf("relationshipToParent" to "fork")),
            "delegatedFrom metadata" to completedSnapshot(threadOverrides = mapOf("delegatedFrom" to JSONObject().put("threadId", "p-1"))),
            "workflowRun metadata" to completedSnapshot(threadOverrides = mapOf("workflowRun" to JSONObject().put("runId", "wf-1"))),
            "linked pull request" to completedSnapshot(threadOverrides = mapOf("linkedPullRequest" to JSONObject().put("url", "https://github.com/org/repo/pull/1"))),
            "open pull request count" to completedSnapshot(threadOverrides = mapOf("openPullRequestCount" to 1)),
            "watched pull request" to completedSnapshot(
                threadOverrides = mapOf(
                    "pullRequests" to JSONArray().put(JSONObject().put("state", "merged").put("watching", true)),
                ),
            ),
            "unclosed pull request" to completedSnapshot(
                threadOverrides = mapOf(
                    "pullRequests" to JSONArray().put(JSONObject().put("state", "open").put("watching", false)),
                ),
            ),
            "pending request count (approval/question)" to completedSnapshot(threadOverrides = mapOf("pendingRequestCount" to 1)),
            "pending request count even while running" to completedSnapshot(
                threadOverrides = mapOf("status" to "running", "activeRunId" to "run-1", "pendingRequestCount" to 1),
            ),
            "actionable proposed plan" to completedSnapshot(threadOverrides = mapOf("hasActionableProposedPlan" to true)),
            "plan interaction mode" to completedSnapshot(threadOverrides = mapOf("interactionMode" to "plan")),
            "blockedOnThreadWait boolean" to completedSnapshot(threadOverrides = mapOf("blockedOnThreadWait" to true)),
            "blockedOnThreadWait object" to completedSnapshot(threadOverrides = mapOf("blockedOnThreadWait" to JSONObject().put("childThreadId", "c-1"))),
            "pending background tasks" to completedSnapshot(
                threadOverrides = mapOf("pendingBackgroundTasks" to JSONArray().put(JSONObject().put("taskId", "bg-1"))),
            ),
            "running subagent count" to completedSnapshot(threadOverrides = mapOf("runningSubagentCount" to 1)),
            "pending guest messages" to completedSnapshot(threadOverrides = mapOf("pendingGuestMessageCount" to 1)),
            "queued user follow-up count" to completedSnapshot(threadOverrides = mapOf("queuedCount" to 1)),
            "queuedMessages array" to completedSnapshot(extraTopLevel = mapOf("queuedMessages" to JSONArray().put(JSONObject().put("id", "q-1")))),
            "second run count" to completedSnapshot(threadOverrides = mapOf("runCount" to 2)),
            "different activeRunId" to completedSnapshot(threadOverrides = mapOf("activeRunId" to "run-2")),
            "different latestRunId" to completedSnapshot(
                threadOverrides = mapOf("latestRunId" to "run-2"),
                recentRuns = JSONArray().put(JSONObject().put("runId", "run-2").put("status", "completed").put("completedAt", "2026-12-17T15:00:09.000Z")),
            ),
            "multiple runs in recentRuns" to completedSnapshot(
                recentRuns = JSONArray()
                    .put(JSONObject().put("runId", "run-2").put("status", "queued").put("completedAt", JSONObject.NULL))
                    .put(JSONObject().put("runId", "run-1").put("status", "completed").put("completedAt", "2026-12-17T15:00:05.000Z")),
            ),
            "steered second user_message in same run" to completedSnapshot(
                items = JSONArray()
                    .put(JSONObject().put("position", 0).put("type", "user_message").put("status", "completed").put("runId", "run-1").put("text", "Frage 1"))
                    .put(JSONObject().put("position", 1).put("type", "user_message").put("status", "completed").put("runId", "run-1").put("text", "Und noch was"))
                    .put(JSONObject().put("position", 2).put("type", "assistant_message").put("status", "completed").put("runId", "run-1").put("text", "Antwort.")),
            ),
            "item from another run" to completedSnapshot(
                items = JSONArray()
                    .put(JSONObject().put("position", 0).put("type", "user_message").put("status", "completed").put("runId", "run-1").put("text", "Frage"))
                    .put(JSONObject().put("position", 1).put("type", "assistant_message").put("status", "completed").put("runId", "run-2").put("text", "Antwort.")),
            ),
            "thread lastError present" to completedSnapshot(threadOverrides = mapOf("lastError" to "Provider error")),
            "waiting thread status" to completedSnapshot(threadOverrides = mapOf("status" to "waiting")),
            "failed thread status" to completedSnapshot(
                threadOverrides = mapOf("status" to "failed"),
                recentRuns = JSONArray().put(JSONObject().put("runId", "run-1").put("status", "failed").put("completedAt", "2026-12-17T15:00:05.000Z")),
            ),
            "interrupted run" to completedSnapshot(
                threadOverrides = mapOf("status" to "interrupted"),
                recentRuns = JSONArray().put(JSONObject().put("runId", "run-1").put("status", "interrupted").put("completedAt", "2026-12-17T15:00:05.000Z")),
            ),
            "cancelled run" to completedSnapshot(
                threadOverrides = mapOf("status" to "cancelled"),
                recentRuns = JSONArray().put(JSONObject().put("runId", "run-1").put("status", "cancelled").put("completedAt", "2026-12-17T15:00:05.000Z")),
            ),
            "completed thread with null completedAt on targetRun" to completedSnapshot(
                recentRuns = JSONArray().put(JSONObject().put("runId", "run-1").put("status", "completed").put("completedAt", JSONObject.NULL)),
            ),
            "failed tool item in timeline" to completedSnapshot(
                items = JSONArray()
                    .put(JSONObject().put("position", 0).put("type", "mcp_tool_call").put("status", "failed").put("runId", "run-1"))
                    .put(JSONObject().put("position", 1).put("type", "assistant_message").put("status", "completed").put("runId", "run-1").put("text", "Fertig.")),
            ),
            "in_progress item in completed thread" to completedSnapshot(
                items = JSONArray()
                    .put(JSONObject().put("position", 0).put("type", "mcp_tool_call").put("status", "in_progress").put("runId", "run-1"))
                    .put(JSONObject().put("position", 1).put("type", "assistant_message").put("status", "completed").put("runId", "run-1").put("text", "Fertig.")),
            ),
            "empty assistant answer" to completedSnapshot(answer = "   "),
            "partial completed thread with only user_message and no more pages" to completedSnapshot(
                threadOverrides = mapOf("itemCount" to 1),
                items = JSONArray()
                    .put(JSONObject().put("position", 0).put("type", "user_message").put("status", "completed").put("runId", "run-1").put("text", "Frage")),
            ),
            "empty completed thread with zero items" to completedSnapshot(
                threadOverrides = mapOf("itemCount" to 0),
                items = JSONArray(),
            ),
            "assistant asks German question" to completedSnapshot(answer = "Es gibt zwei Kalender. Welchen davon meinst du?"),
            "assistant asks markdown bold question" to completedSnapshot(answer = "**Soll ich den Termin für dich absagen?**"),
            "assistant asks confirmation without question mark (DE)" to completedSnapshot(answer = "Bitte bestätige kurz, bevor ich fortfahre."),
            "assistant asks follow-up question (EN)" to completedSnapshot(answer = "Would you like me to open that message?"),
            "assistant asks choice without question mark (EN)" to completedSnapshot(answer = "Please let me know which calendar you prefer."),
        )

        for ((label, snap) in cases) {
            assertEquals("Expected KEEP (lookups) for: $label", Decision.KEEP, SettlePolicy.inspect(snap, "run-1", "lookups"))
            assertEquals("Expected KEEP (all) for: $label", Decision.KEEP, SettlePolicy.inspect(snap, "run-1", "all"))
        }

        // Disqualifying timeline item types in both modes.
        val badTypes = listOf(
            "user_input_request",
            "user_input",
            "approval_request",
            "permission_request",
            "proposed_plan",
            "plan",
            "secret_request",
            "link_request",
            "handoff_request",
            "feedback_request",
            "error",
            "run_interrupt_request",
            "run_interrupt_result",
            "fork",
            "thread_created",
        )
        for (badType in badTypes) {
            val snap = completedSnapshot(
                items = JSONArray()
                    .put(JSONObject().put("position", 0).put("type", badType).put("status", "completed").put("runId", "run-1"))
                    .put(JSONObject().put("position", 1).put("type", "assistant_message").put("status", "completed").put("runId", "run-1").put("text", "Erledigt.")),
            )
            assertEquals("Disqualifying item type $badType", Decision.KEEP, SettlePolicy.inspect(snap, "run-1", "all"))
        }

        // Invalid call arguments or malformed snapshots fail closed to KEEP.
        val valid = completedSnapshot()
        assertEquals(Decision.KEEP, SettlePolicy.inspect(valid, "run-1", "off"))
        assertEquals(Decision.KEEP, SettlePolicy.inspect(valid, "run-1", "invalid"))
        assertEquals(Decision.KEEP, SettlePolicy.inspect(valid, "", "lookups"))
        assertEquals(Decision.KEEP, SettlePolicy.inspect(valid, "   ", "lookups"))
        assertEquals(Decision.KEEP, SettlePolicy.inspect(JSONObject(), "run-1", "lookups"))
        assertEquals(Decision.KEEP, SettlePolicy.inspect(JSONObject().put("thread", JSONObject()), "run-1", "lookups"))
    }

    private fun completedSnapshot(
        threadId: String = "thread-1",
        runId: String = "run-1",
        answer: String = "Heute stehen um 10:00 Uhr Team-Sync und um 15:00 Uhr Einkauf an.",
        threadOverrides: Map<String, Any?> = emptyMap(),
        recentRuns: JSONArray? = null,
        items: JSONArray? = null,
        hasMore: Boolean = false,
        extraTopLevel: Map<String, Any?> = emptyMap(),
    ): JSONObject {
        val thread = JSONObject()
            .put("threadId", threadId)
            .put("title", "Termine für heute")
            .put("status", "completed")
            .put("activeRunId", JSONObject.NULL)
            .put("latestRunId", runId)
            .put("runCount", 1)
            .put("itemCount", 2)
            .put("pendingRequestCount", 0)
            .put("settled", false)
            .put("settledAt", JSONObject.NULL)
            .put("archived", false)
            .put("pinned", false)
            .put("snoozed", false)
            .put("blockedOnThreadWait", false)
            .put("pendingBackgroundTasks", JSONArray())
        for ((k, v) in threadOverrides) {
            thread.put(k, v ?: JSONObject.NULL)
        }

        val runs = recentRuns ?: JSONArray().put(
            JSONObject()
                .put("runId", runId)
                .put("status", "completed")
                .put("completedAt", "2026-12-17T15:00:05.000Z"),
        )
        val timeline = items ?: JSONArray()
            .put(
                JSONObject()
                    .put("position", 0)
                    .put("type", "user_message")
                    .put("status", "completed")
                    .put("runId", runId)
                    .put("text", "Was steht heute in meinem Kalender?"),
            )
            .put(
                JSONObject()
                    .put("position", 1)
                    .put("type", "assistant_message")
                    .put("status", "completed")
                    .put("runId", runId)
                    .put("text", answer),
            )

        val root = JSONObject()
            .put("thread", thread)
            .put("recentRuns", runs)
            .put("items", timeline)
            .put("hasMore", hasMore)
        for ((k, v) in extraTopLevel) {
            root.put(k, v ?: JSONObject.NULL)
        }
        return root
    }
}
