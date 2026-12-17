package dev.t3talk

import org.junit.Assert.*
import org.junit.Test

class WorkStatusTest {
    private val api = DemoApi()
    private val run = api.jobs[0]
    private val done = api.jobs[2]
    private val other = api.jobs[1]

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
            title = "T3 Talk · Kalender", subject = "Termine für morgen")
        val one = jobs.accepted(accepted, run.title, Selection("talk", null))
        jobs.observed(one, run.copy(status = "completed"))
        jobs.accepted(accepted.copy(runId = "second", subject = "Wettervorhersage"), run.title, Selection("talk", null))
        jobs.refreshTitles(listOf(run.copy(title = "Neuer Titel")))
        assertEquals(listOf("Wettervorhersage", "Termine für morgen"), jobs.entries.map { WorkStatus.of(it, null).title })
        assertEquals("1 läuft · 1 fertig", jobs.summary)
    }
}
