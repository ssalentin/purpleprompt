package dev.t3talk

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class ConversationTest {
    private lateinit var api: DemoApi
    private lateinit var peer: DemoPeer
    private lateinit var call: LiveCall
    private var ends = 0

    private fun begin(subscription: Boolean = true, direct: Boolean = false, s: Speech = Speech()) {
        api = DemoApi(subscription)
        withCatalog(api)
        peer = DemoPeer()
        call = LiveCall(api, api.catalog().voices.first(), { listener ->
            peer.listener = listener
            peer
        }, {}, { call.close(); ends++ }, directMode = direct, speech = s)
        Talk.call = call
        call.start()
        until { call.listening }
    }

    private fun turn(text: String, id: String = "user1") {
        call.event(JSONObject().put("type", "turn.done").put("turn", JSONObject()
            .put("id", id).put("role", "user").put("end_ms", 2300).put("transcript", text)).toString())
    }

    private fun delegate(id: String = "d1", turn: String = "user1") {
        call.event("""{"type":"delegation.created","item":{"id":"$id","type":"delegation","target":"client","user_bidi_turn_id":"$turn"}}""")
    }
    private fun delta(text: String, user: Boolean = true) {
        call.event(JSONObject().put("type", if (user) "input_transcript.added" else "output_transcript.added")
            .put("item", JSONObject().put("text", text)).toString())
    }
    private fun apiDelta(text: String) {
        call.event(JSONObject().put("type", "session.input_transcript.delta").put("delta", text).toString())
    }

    @After fun reset() {
        if (::call.isInitialized) call.close()
        Talk.call = null
        Talk.api = null
        Talk.jobs = emptyList()
        Talk.catalog = null
    }

    @Test fun greetsOnceAndYieldsTheFloorToSpeech() {
        begin(s = Speech(greeting = "personal", salutation = "Moin, wie geht’s?"))
        advance(600)
        call.event("""{"type":"session.started"}""")
        advance(2000)
        val frame = peer.outbound.single()
        assertEquals("session.context.append", frame.getString("type"))
        assertTrue(frame.toString().contains("Moin"))
        assertTrue(peer.mic)
        assertTrue(api.submitted.isEmpty())
        call.close()
        begin()
        call.level(.7f); call.level(.8f)
        advance(600)
        assertTrue(peer.outbound.isEmpty())
        call.close()
        begin()
        delta("Hallo")
        advance(600)
        assertTrue(peer.outbound.isEmpty())
        call.close()
        begin(s = Speech(greeting = "off"))
        advance(900)
        assertTrue(peer.outbound.isEmpty())
    }

    @Test fun publicApiUsesInstructionsForGreetingAndAcknowledgementCanBeSilent() {
        begin(subscription = false, s = Speech(reactions = "quiet"))
        advance(650)
        assertEquals("session.instructions.append", peer.outbound.single().getString("type"))
        apiDelta("Prüfe die App")
        call.event("""{"type":"session.delegation.created","delegation":{"id":"q","target":"client","type":"delegation"}}""")
        assertEquals("session.thinking.append", peer.outbound.last().getString("type"))
        assertEquals("", peer.outbound.last().getString("content"))
        assertEquals("q", peer.outbound.last().getString("delegation_id"))
    }

    @Test fun navigationMakesRoomForDirectionsWithoutEndingOrUnmutingTheCall() {
        begin()
        call.navigation(true)
        assertFalse(peer.mic)
        assertFalse(peer.playing)
        assertEquals("Ansage läuft",call.status)
        advance(3000)
        assertEquals(0, ends)
        assertTrue(peer.outbound.isEmpty())
        call.navigation(false)
        assertTrue(peer.mic && peer.playing)
        call.toggleMute()
        assertFalse(peer.mic)
        call.navigation(true)
        call.network(false)
        call.navigation(false)
        call.network(true)
        assertFalse(peer.mic)
        assertTrue(peer.playing)
        assertTrue(call.muted)
        call.toggleMute()
        assertTrue(peer.mic)
        call.playback(.52f)
        assertEquals("T3 spricht", call.status)
        assertTrue(peer.mic)
        call.navigation(true)
        call.navigation(false)
        assertEquals(1, peer.outbound.count { it.optString("channel") == "speakable" })
        assertEquals(0, ends)
    }

    @Test fun farewellIsLocalButQuotingOneOrSayingStopToAJobIsNotAHangup() {
        begin()
        delta("Tschüss!", user = false)
        turn("Wie sagt man Tschüss auf Englisch?", "a")
        turn("Bitte leg noch nicht auf.", "b")
        turn("Beende den Auftrag.", "c")
        turn("Sag ihr Tschüss.", "d")
        advance(2000)
        assertEquals(0, ends)
        call.close()
        for (bye in listOf("Tschüss!", "Danke, tschüss.", "Tschüss, bis später!", "Okay, das war’s. Ciao!",
            "Beende das Gespräch.", "Leg bitte auf!", "Mach’s gut!", "Auf Wiederhören.", "Bye bye!")) {
            val before = ends
            begin(direct = true)
            delta(bye)
            delegate()
            turn(bye)
            advance(3000)
            assertEquals(bye, before + 1, ends)
            assertTrue(api.submitted.isEmpty())
            assertFalse(peer.mic)
            assertEquals("session.close", JSONObject(requireNotNull(peer.closed)).getString("type"))
        }
    }

    @Test fun publicApiWaitsForFinalWordsBeforeHangingUp() {
        begin(subscription = false)
        apiDelta("Tschüss")
        advance(350)
        apiDelta(" ist unser Stichwort für später")
        advance(1400)
        assertEquals(0, ends)
        call.close()
        begin(subscription = false)
        apiDelta("Danke, tsch")
        apiDelta("üss!")
        advance(1300)
        assertEquals(1,ends)
    }

    @Test fun handoffUsesWholeUtteranceAcrossInterjectionsAndDuplicateEvents() {
        begin(direct = true)
        val order = "Prüfe im Webshop bitte die Rechnung"
        delta("Prüfe im Webshop")
        delta("Mhm",false)
        delegate()
        advance(520)
        assertTrue(api.submitted.isEmpty())
        delta(" bitte die Rechnung")
        turn(order)
        turn(order)
        delegate("duplicate")
        advance(450)
        until { api.submitted.isNotEmpty() && call.jobs.size == 1 }
        advance(3000)
        assertEquals(listOf(order), api.submitted.map { it.second })
        assertEquals("lookups",api.submitted.single().first.autoSettle)
        assertEquals("1 läuft",call.jobs.summary)
        assertEquals(1,call.busy)
        api.result = api.jobs.first().copy(status="completed",text="Fertig.")
        repeat(5) { advance(3000); Thread.sleep(25) }
        until { call.busy == 0 }
        assertEquals("1 fertig",call.jobs.summary)
        assertEquals(1,call.jobs.size)
        assertEquals(1,peer.outbound.count { it.optString("channel") == "speakable" })
    }

    @Test fun globalWorkersCannotInflateCallTotalsAndRunsAreDistinctFromThreads() {
        begin()
        assertEquals(2,Talk.activeCount)
        assertEquals("Noch keine Aufträge",call.jobs.summary)
        val job = api.jobs.first()
        val accepted = Dispatch(job.id,job.runId,job.title,true,job.projectId)
        val a = call.jobs.accepted(accepted,job.title,Talk.current)
        val b = call.jobs.accepted(accepted,job.title,Talk.current)
        assertEquals(a,b)
        call.jobs.observed(a,job.copy(status = "completed"))
        val c = call.jobs.accepted(accepted.copy(runId="next"),"Nächster Auftrag",Talk.current)
        call.jobs.observed(c,job.copy(runId="next",status="waiting",waiting=true))
        call.jobs.refresh(api.jobs)
        assertEquals("1 wartet · 1 fertig",call.jobs.summary)
        assertEquals(2,call.jobs.size)
        call.jobs.observed(c,job.copy(runId="next",status="failed"))
        assertEquals("1 fertig · 1 fehlgeschlagen",call.jobs.summary)
        call.submit("Wie viele Aufträge laufen gerade?",direct = false)
        assertTrue(api.submitted.isEmpty())
        assertFalse(ConversationJobs.asksAboutCall("Wie viele Threads laufen gerade in T3?"))
        assertFalse(ConversationJobs.asksAboutCall("Wie viele Threads laufen gerade?"))
        assertTrue(ConversationJobs.asksAboutCall("Wie viele Threads laufen in diesem Gespräch?"))
    }

    @Test fun preferencesSurviveRelaunchAndUnsupportedModelsResetToTheServerDefault() {
        val s = Speech(language = "de-CH",model = "gpt-live-1",custom = "Duzen",reactions = "quiet",
            interject = true,pitch = "low",pace = "fast",style = "warm",greeting = "personal",salutation = "Hoi!")
        assertEquals(s, Speech.read(s.save(), listOf("gpt-live-1")))
        assertEquals("gpt-live-1.1-codex",Speech.read(s.save(),listOf("gpt-live-1.1-codex")).model)
        assertEquals("de", Speech.read("""{"language":"bogus"}""", emptyList()).language)
        assertFalse(s.forSession().has("salutation"))
        assertFalse(s.forSession().has("voice"))
    }
}
