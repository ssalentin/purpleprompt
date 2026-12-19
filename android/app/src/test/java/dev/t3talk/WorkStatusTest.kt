package dev.t3talk

import org.junit.Assert.*
import org.junit.Test

class WorkStatusTest {
    private val api = DemoApi()
    private val run = api.jobs[0]
    private val done = api.jobs[2]
    private val other = api.jobs[1]

    @Test fun oldAndNewMainThreadsShowTheProjectWithoutTheAppPrefix() {
        for (prefix in listOf("T3 Talk", "Purple Prompt")) {
            assertEquals("Kalender", run.copy(title = "$prefix · Kalender").taskTitle)
        }
        assertEquals("Purple Prompt", displayProject("purpleprompt"))
        assertEquals("T3 Talk", displayProject("t3talk"))
    }

    @Test fun activeWorkSurvivesNewerCompletionsAndQuestionsStayFirst() {
        val ask = other.copy(waiting = true, question = "Welcher Branch?")
        val focus = WorkStatus.current(listOf(done, run, ask), true, api.catalog())!!
        assertEquals(WorkStatus.Tone.ATTENTION, focus.tone)
        assertEquals("Rückfrage an dich", focus.action)
        assertEquals("Welcher Branch?", focus.note)
        assertEquals(1, focus.more)
        assertEquals(ask.title, focus.title)
        assertEquals(run.title, WorkStatus.current(listOf(done, run), false, api.catalog())!!.title)
        assertEquals(WorkStatus.Tone.WORKING, WorkStatus.current(listOf(done), true, null)!!.tone)
        assertEquals(WorkStatus.Tone.DONE, WorkStatus.current(listOf(done), false, null)!!.tone)
        assertNull(WorkStatus.current(emptyList(), false, null))
    }

    @Test fun activityIsBoundToTheSpecificRunAndNeverShowsCommandsOrSpeculativeProgress() {
        val command = ActivityLine("cmd argument", "", "command_execution", status = "running")
        val item = run.copy(activity = listOf(command), model = "neon")
        fun status(job: Job) = WorkStatus.of(job, api.catalog())
        val work = status(item)
        assertEquals("Führt Befehl aus", work.action)
        assertEquals("Gemini Neon", work.actor)
        assertFalse(work.toString().contains(command.text))
        assertEquals("Befehl ausgeführt", status(item.copy(activity = listOf(command.copy(status = "completed")))).action)
        assertEquals("In Arbeit", status(item.copy(activity = listOf(command.copy(status = "")))).action)
        assertEquals("Durchsucht das Web", status(item.copy(activity = listOf(command.copy(kind = "web_search")))).action)
        assertEquals("Warteschlange", status(item.copy(status = "queued")).action)
        assertEquals("Fehler", status(item.copy(status = "failed")).action)
        assertEquals(WorkStatus.Tone.QUEUED, status(item.copy(blocked = true)).tone)
        assertEquals(WorkStatus.Tone.INACTIVE, status(item.copy(status = "cancelled")).tone)
    }

    @Test fun oneMainThreadKeepsSeparateTopicsEvenAfterRefreshAndTitleChanges() {
        val jobs = ConversationJobs()
        val accepted = Dispatch(run.id, run.runId, "Start", true, run.projectId, main = true,
            title = "Purple Prompt · Kalender", subject = "Termine für morgen")
        val one = jobs.accepted(accepted, run.title, Selection("talk", null))
        val follow = accepted.copy(runId = null, subject = "Rückfrage")
        assertEquals(one, jobs.accepted(follow, run.title, Selection("talk", null)))
        jobs.observed(one, run.copy(status = "completed"))
        jobs.accepted(accepted.copy(runId = "second", subject = "Wettervorhersage"), run.title, Selection("talk", null))
        jobs.refreshTitles(listOf(run.copy(title = "Neuer Titel")))
        assertEquals(listOf("Wettervorhersage", "Termine für morgen"), jobs.entries.map { WorkStatus.of(it, null).title })
        assertEquals("1 läuft · 1 fertig", jobs.summary)
        assertTrue(jobs.spoken().contains("Termine für morgen"))
        assertTrue(jobs.spoken().contains("Wettervorhersage"))
        assertFalse(jobs.spoken().contains("Neuer Titel"))
    }

    @Test fun sideRunKeepsItsOwnHeadingWhenT3RenamesTheThread() {
        val jobs = ConversationJobs()
        val heading = "Welche Bücher von Terry Pratchett habe ich noch nicht gelesen?"
        val receipt = Dispatch(run.id, run.runId, "Start", true, run.projectId, title = "Bücher von Terry",
            subject = heading)
        val key = jobs.accepted(receipt, run.title, Selection(run.projectId, null))
        jobs.observed(key, run)
        jobs.refreshTitles(listOf(run.copy(title = "Leseliste")))
        assertEquals("Leseliste", jobs.entries.single().title)
        assertEquals(heading, WorkStatus.current(jobs.entries, false, null)?.title)
        assertTrue(jobs.spoken().contains(heading))
    }

    @Test fun onlyTheSameRunsCompletedPlanCanClarifyARestartedQuestion() {
        val jobs = ConversationJobs()
        val message = "Wurden schon die, ähm, der Bericht von Mond-Falten erstellt? Für den Export."
        val receipt = Dispatch(run.id, run.runId, "Start", true, run.projectId, main = true,
            title = "Alter Hauptthread", subject = "Wurden schon die, ähm, der Bericht von Mond-Falten erstellt?")
        val target = Selection(run.projectId, null)
        val key = jobs.accepted(receipt, run.title, target, message)
        val question = "Wurde der PDF-Bericht bereits erstellt?"
        val plan = ActivityLine("Ich prüfe im Archiv, ob der **PDF-Bericht** bereits erstellt wurde und wo er liegt.",
            "", "assistant_message", status = "completed")
        val update = run.copy(activity = listOf(plan, ActivityLine("do not display", "", "dynamic_tool", status = "completed")))
        fun title() = WorkStatus.current(jobs.entries, false, null)?.title
        assertEquals("Bericht prüfen", title())
        jobs.observed(key, update.copy(runId = "other"))
        jobs.observed(key, update.copy(id = "other"))
        jobs.observed(key, update.copy(runId = null))
        jobs.observed(key, update.copy(activity = listOf(plan.copy(kind = "command_execution"),
            plan.copy(status = "streaming"), plan.copy(text = plan.text.replace("Bericht", "Antrag")),
            plan.copy(text = plan.text.replace("PDF", "Emma")), plan.copy(text = plan.text.replace("PDF", "123456")),
            plan.copy(text = plan.text.replace("erstellt", "vernichtet")),
            plan.copy(text = plan.text.replace("bereits", "nicht")))))
        assertEquals("Bericht prüfen", title())
        jobs.observed(key, update)
        assertEquals(question, title())
        jobs.observed(key, update.copy(activity = emptyList()))
        jobs.accepted(receipt.copy(subject = "Ja"), run.title, target, "Ja")
        jobs.refreshTitles(listOf(update.copy(title = "Frisch benannter Thread")))
        jobs.observed(key, update.copy(status = "completed",
            activity = listOf(plan.copy(text = "Falls du den ABC-Bericht meinst: nein."))))
        assertEquals(question, title())
        assertEquals(question, jobs.subjectOf(run))
        assertTrue(jobs.spoken().contains(question))
        assertFalse(jobs.spoken().contains("Mond-Falten"))
        val clear = "Wurde der Bericht von NOVA24 schon erstellt?"
        val second = jobs.accepted(receipt.copy(runId = "second", subject = clear), run.title, target, clear)
        jobs.observed(second, update.copy(runId = "second"))
        assertEquals(listOf(clear, question), jobs.entries.map { it.taskTitle })
    }

    @Test fun anUnknownRunCanAcquireItsOwnTopicOnceButNotAnAnswerOrSecret() {
        val jobs = ConversationJobs()
        val receipt = Dispatch(run.id, null, "OK", true, run.projectId, subject = "Check package")
        val key = jobs.accepted(receipt, run.title, Selection(run.projectId, null), "Has the, um, the package arrived?")
        val plan = ActivityLine("I’ll check whether the package has arrived.", "", "assistant_message", status = "completed")
        jobs.observed(key, run.copy(runId = null, activity = listOf(plan)))
        assertEquals("Check package", jobs.entries.single().taskTitle)
        val resolved = jobs.observed(key, run.copy(activity = listOf(plan.copy(text = "Your package code is 123456."))))
        assertEquals(run.runId, resolved.run)
        assertEquals("Check package", jobs.entries.single().taskTitle)
        jobs.observed(resolved, run.copy(activity = listOf(plan)))
        assertEquals("Has the package arrived?", jobs.entries.single().taskTitle)
        val redacted = jobs.accepted(receipt.copy(runId = "private", subject = "Zugangsdaten"),
            run.title, Selection(run.projectId, null), "Has the, um, the package arrived?")
        jobs.observed(redacted, run.copy(runId = "private", activity = listOf(plan)))
        assertEquals("Zugangsdaten", jobs.entries.first().taskTitle)
    }

    @Test fun legacyReceiptWithoutAHeadingPicksUpTheNativeTitleOnceItArrives() {
        val jobs = ConversationJobs()
        val receipt = Dispatch(run.id, run.runId, "Start", true, run.projectId, title = "Frühstück")
        jobs.accepted(receipt, run.title, Selection(run.projectId, null))
        jobs.refreshTitles(listOf(run.copy(title = "Frühstück für Sonntag planen")))
        assertEquals("Frühstück für Sonntag planen", jobs.entries.single().taskTitle)
        assertTrue(jobs.spoken().contains("Frühstück für Sonntag planen"))
    }

    @Test fun threadViewCollapsesSameThreadRunsAndAdoptsRegeneratedTitle() {
        val jobs = ConversationJobs()
        val first = Dispatch(run.id, "run-a", "Start", true, run.projectId, main = true,
            title = "Wechsel bestätigt", subject = "Wechsel bestätigt")
        val second = Dispatch(run.id, "run-b", "Weiter", true, run.projectId, main = true,
            title = "Wechsel bestätigt", subject = "Brief 19 planen")
        val keyA = jobs.accepted(first, "Wechsel bestätigt", Selection(run.projectId, null))
        val keyB = jobs.accepted(second, "Wechsel bestätigt", Selection(run.projectId, null))
        jobs.observed(keyA, run.copy(runId = "run-a", status = "completed"))
        jobs.observed(keyB, run.copy(runId = "run-b", status = "running"))

        // Two runs in one thread collapse to a single thread row and count.
        assertEquals(2, jobs.entries.size)
        assertEquals(1, jobs.threads.size)
        assertEquals("1 läuft", jobs.threadSummary)
        assertEquals("Brief 19 planen", jobs.threads.single().taskTitle)

        // A second distinct thread counts separately.
        val otherKey = jobs.accepted(Dispatch(other.id, "run-c", "Start", true, other.projectId,
            title = "Build prüfen", subject = "Build prüfen"), "Build prüfen", Selection(other.projectId, null))
        jobs.observed(otherKey, other.copy(runId = "run-c", status = "running"))
        assertEquals(2, jobs.threads.size)
        assertEquals("2 laufen", jobs.threadSummary)

        // Regenerated T3 title replaces stale run subject (but never "Zugangsdaten").
        jobs.markTitleRegenerated(run.id)
        jobs.refreshTitles(listOf(run.copy(title = "Weihnachtswichtel: Brief 19 & Schatzsuche")))
        assertEquals("Weihnachtswichtel: Brief 19 & Schatzsuche", jobs.threads.first { it.id == run.id }.taskTitle)

        val secret = Dispatch("secret-thread", "run-s", "Start", true, run.projectId, title = "Alt", subject = "Zugangsdaten")
        jobs.accepted(secret, "Alt", Selection(run.projectId, null))
        jobs.markTitleRegenerated("secret-thread")
        jobs.refreshTitles(listOf(run.copy(id = "secret-thread", title = "Passwort-Thread")))
        assertEquals("Zugangsdaten", jobs.threads.first { it.id == "secret-thread" }.taskTitle)
    }
}
