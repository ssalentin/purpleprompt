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

    @Test fun legacyReceiptWithoutAHeadingPicksUpTheNativeTitleOnceItArrives() {
        val jobs = ConversationJobs()
        val receipt = Dispatch(run.id, run.runId, "Start", true, run.projectId, title = "Frühstück")
        jobs.accepted(receipt, run.title, Selection(run.projectId, null))
        jobs.refreshTitles(listOf(run.copy(title = "Frühstück für Sonntag planen")))
        assertEquals("Frühstück für Sonntag planen", jobs.entries.single().taskTitle)
        assertTrue(jobs.spoken().contains("Frühstück für Sonntag planen"))
    }
}
