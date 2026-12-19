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

    private fun begin(
        subscription: Boolean = true,
        direct: Boolean = false,
        s: Speech = Speech(),
        refiner: ((String, String) -> String?)? = null,
    ) {
        api = DemoApi(subscription)
        withCatalog(api)
        peer = DemoPeer()
        call = LiveCall(api, api.catalog().voices.first(), { listener ->
            peer.listener = listener
            peer
        }, {}, { call.close(); ends++ }, directMode = direct, speech = s, titleRefiner = refiner)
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
    private fun apiOutputDelta(text: String) {
        call.event(JSONObject().put("type", "session.output_transcript.delta").put("delta", text).toString())
    }

    @After fun reset() {
        if (::call.isInitialized) call.close()
        Talk.call = null
        Talk.api = null
        Talk.jobs = emptyList()
        Talk.catalog = null
    }

    private fun attachCamera(automatic: Boolean = false) {
        call.camera.host = object : CameraHost {
            override val visible = true
            override val automaticChecks = automatic
            override fun authorize(camera: LiveCamera, voice: Boolean, allow: () -> Unit) = allow()
            override fun show(port: CameraPort, lens: Lens) =
                port.preview(org.robolectric.RuntimeEnvironment.getApplication(), lens)
            override fun hide() = Unit
        }
    }

    @Test fun cameraCommandsNeedACompleteStandaloneUserInstruction() {
        for (text in listOf("Kannst du die Kamera anschalten?", "Kamera an ist ein Befehl",
            "Schalte die Kamera nicht ein", "Sag Kamera an", "Kamera an und lösche etwas", "camera", "camera?",
            "Switch on camera off", "Ich sagte Kamera aus", "Bitte das Bild prüfen und senden")) {
            assertNull(text, CameraCommand.parse(text))
        }
        assertEquals(CameraCommand.FRONT, CameraCommand.parse("Schalte bitte die Frontkamera ein!"))
        assertEquals(CameraCommand.BACK, CameraCommand.parse("Rückkamera an."))
        assertEquals(CameraCommand.BACK, CameraCommand.parse("Turn on the rear camera."))
        assertEquals(CameraCommand.FRONT, CameraCommand.parse("Please turn on the front camera."))
        assertEquals(CameraCommand.FLIP, CameraCommand.parse("Switch camera."))
        assertEquals(CameraCommand.OFF, CameraCommand.parse("Kamera aus, bitte!"))
        assertEquals(CameraCommand.OFF, CameraCommand.parse("Turn off the camera."))
        assertEquals(CameraCommand.DESCRIBE, CameraCommand.parse("Bild prüfen!"))
        assertEquals(CameraCommand.LIGHT_ON, CameraCommand.parse("Kameralicht an."))
        assertEquals(CameraCommand.LIGHT_OFF, CameraCommand.parse("Turn off the camera light."))
        assertNull(CameraCommand.parse("Mach bitte das Licht an und starte die Kamera"))
        assertNull(CameraCommand.parse("Camera light on?"))
    }

    @Test fun automaticFactsStayInLiveAndAreInvalidatedAfterReconnecting() {
        begin(direct = true)
        attachCamera(automatic = true)
        turn("Rückkamera an.")
        until { call.camera.checks.status == SceneStatus.CURRENT }
        fun context() = peer.outbound.filter { it.optString("type") == "session.context.append" }
        val update = context().last()
        assertEquals("commentary", update.getString("channel"))
        assertTrue(update.toString().contains("CAMERA FACTS"))
        assertTrue(update.toString().contains("7248"))
        assertFalse(context().any { it.toString().contains("rear camera", ignoreCase = true) })
        peer.video.color += 60
        turn("Was steht da?", "question")
        delegate("image", "question")
        advance(500)
        until { call.camera.checks.status == SceneStatus.CURRENT }
        assertEquals(2, peer.video.images)
        assertEquals("speakable", context().last().getString("channel"))
        call.network(false)
        call.network(true)
        assertTrue(context().last().toString().contains("Camera is OFF"))
        advance(20000)
        assertFalse(call.camera.active)
        assertTrue(api.submitted.isEmpty())
        assertEquals(2, peer.video.images)
    }

    @Test fun visualQuestionsDuringCameraStartupFollowOnlyTheRequestedView() {
        begin(direct = true)
        attachCamera(automatic = true)
        peer.video.ready = false
        turn("Kamera an")
        turn("Was siehst du?", "beforeVideo")
        assertTrue(call.camera.active && !call.camera.sending)
        assertEquals(0, peer.video.images)
        peer.video.callback!!.invoke(true)
        until { call.camera.checks.status == SceneStatus.CURRENT }
        val result = peer.outbound.last()
        assertTrue(result.toString().contains("7248"))
        assertEquals("speakable", result.getString("channel"))
        turn("Kamera wechseln", "rear")
        turn("Was halte ich in der Hand?", "anotherQuestion")
        turn("Kamera wechseln", "front")
        peer.video.callback!!.invoke(true)
        until { call.camera.checks.status == SceneStatus.CURRENT }
        assertEquals("commentary", peer.outbound.last().getString("channel"))
        assertEquals(2, peer.video.images)
        assertTrue(api.submitted.isEmpty())
    }

    @Test fun lightRequiresARearFlashAndCannotSurviveALensChangeOrMute() {
        begin()
        attachCamera()
        val camera = call.camera
        fun light() = camera.command(CameraCommand.LIGHT_ON, voice = false)
        turn("Kamera an")
        light()
        assertFalse(camera.hasTorch || peer.video.lit)
        peer.video.flash = false
        turn("Rückkamera an", "back")
        light()
        assertFalse(camera.hasTorch || peer.video.lit)
        peer.video.flash = true
        var apply: ((Boolean) -> Unit)? = null
        peer.video.lightResult = { _, done -> assertNull(apply); apply = done }
        light()
        light()
        assertTrue(camera.changingLight)
        assertFalse(camera.lightOn)
        turn("Kamera wechseln", "flip")
        checkNotNull(apply)(true)
        assertFalse(camera.changingLight || camera.lightOn || camera.hasTorch)
        turn("Rückkamera an", "back2")
        peer.video.lightResult = { _, done -> done(false) }
        light()
        assertFalse(camera.lightOn || camera.changingLight)
        assertTrue(camera.sending && peer.mic)
        peer.video.lightResult = { on, done -> peer.video.lit = on; done(true) }
        light()
        assertTrue(camera.lightOn && peer.video.lit)
        call.toggleMute()
        assertFalse(camera.active || camera.lightOn || peer.video.lit)
        assertTrue(api.submitted.isEmpty())
    }

    @Test fun cameraCommandsAndVisualQuestionsNeverBecomeProjectJobs() {
        begin(direct = true)
        attachCamera()
        delta("Kamera an", user = false)
        delta("Kamera an")
        delegate()
        advance(400)
        assertFalse(call.camera.active)
        turn("Kamera an!")
        turn("Kamera an!")
        assertEquals(1, peer.video.starts)
        assertEquals(Lens.FRONT, peer.video.started)
        delegate("second")
        delta("Kamera wechseln")
        turn("Kamera wechseln.", "user2")
        assertEquals(Lens.BACK, peer.video.started)
        turn("Schalte die Frontkamera ein", "user3")
        assertEquals(Lens.FRONT, peer.video.started)
        turn("Rückkamera an", "user4")
        assertEquals(Lens.BACK, peer.video.started)
        delta("Was steht auf dem Schild?")
        delegate("visual", "user5")
        turn("Was steht auf dem Schild?", "user5")
        turn("Kamera aus.", "stop")
        advance(2800)
        assertTrue(api.submitted.isEmpty())
        assertFalse(call.camera.active)
        assertNull(peer.video.started)
        assertTrue(peer.mic)
        turn("Prüfe den aktuellen Build.", "ordinary")
        advance(160)
        until { api.submitted.isNotEmpty() }
        assertEquals("Prüfe den aktuellen Build.", api.submitted.single().second)
    }

    @Test fun onlyExplicitlyAddressedSpeechReachesT3WhileSharing() {
        begin(direct = true)
        attachCamera()
        turn("Kamera an")
        delta("Schild mit vertraulichem Text", user = false)
        turn("T3, prüfe die Tests.", "order")
        advance(120)
        until { api.submitted.isNotEmpty() }
        assertEquals("T3, prüfe die Tests.", api.submitted.single().second)
        call.toggleMute()
        assertNull(peer.video.started)
        call.toggleMute()
        assertFalse(call.camera.active)
        turn("Kamera an.", "again")
        assertTrue(call.camera.active)
        call.navigation(true)
        assertFalse(call.camera.active)
        call.navigation(false)
        turn("Kamera an.", "more")
        call.network(false)
        call.network(true)
        assertFalse(call.camera.active)
        assertTrue(peer.mic)
    }

    @Test fun lateDuplicateOfAStartCommandDoesNotReopenTheCamera() {
        begin()
        attachCamera()
        turn("Kamera an")
        turn("Kamera aus", "stop")
        repeat(15) { turn("Test", "other-$it") }
        turn("Kamera an")
        assertFalse(call.camera.active)
        assertEquals(1, peer.video.starts)
    }

    @Test fun confirmedSettingsOverridePreferencesAndAnAudioModelCantOpenVideo() {
        api = DemoApi(subscription = false)
        withCatalog(api)
        peer = DemoPeer()
        peer.startedEvent = """{"type":"session.started","session":{"model":"gpt-live-1.1","speech_eagerness":"low"}}"""
        call = peer.newCall(api)
        Talk.call = call
        call.start()
        until { call.listening }
        attachCamera()
        assertEquals("gpt-live-1.1", call.liveModel)
        assertEquals("low", call.sessionSettings?.eagerness)
        assertFalse(call.camera.enabled)
        call.camera.command(CameraCommand.FRONT)
        assertNull(peer.video.started)
        assertTrue(call.listening)
    }

    @Test fun apiFragmentsWaitForSilenceAndCannotReviveCameraAfterMute() {
        begin(subscription = false)
        attachCamera()
        apiDelta("Kamera an")
        advance(800)
        apiDelta(" ist unser Stichwort.")
        advance(1300)
        assertFalse(call.camera.active)
        apiDelta("Kame")
        apiDelta("ra an.")
        call.event("""{"type":"session.delegation.created","delegation":{"id":"q","target":"client","type":"delegation"}}""")
        advance(1200)
        assertEquals(Lens.FRONT, peer.video.started)
        apiDelta("Kamera wechseln.")
        advance(1250)
        assertEquals(Lens.BACK, peer.video.started)
        apiDelta("Kamera aus.")
        advance(1250)
        assertFalse(call.camera.active)
        apiDelta("Kamera an")
        call.toggleMute()
        call.toggleMute()
        advance(2000)
        assertFalse(call.camera.active)
        assertTrue(api.submitted.isEmpty())
    }

    @Test fun neverSubstituteAnotherLensOrStartFromAnUncorrelatedHandoff() {
        begin()
        peer.video.lenses = setOf(Lens.FRONT)
        attachCamera()
        delta("Rückkamera an")
        delegate()
        advance(2500)
        assertTrue(api.submitted.isEmpty())
        assertEquals(0, peer.video.starts)
        turn("Rückkamera an")
        assertFalse(call.camera.active)
        turn("Kamera an", "user2")
        assertEquals(Lens.FRONT, peer.video.started)
        turn("Kamera wechseln", "user3")
        assertEquals(1, peer.video.starts)
        assertEquals(Lens.FRONT, peer.video.started)
        call.close()
        assertNull(peer.video.started)
    }

    @Test fun staleVideoCallbacksAndEncoderFailureLeaveAudioAlone() {
        begin()
        attachCamera()
        peer.video.ready = false
        turn("Kamera an")
        val first = checkNotNull(peer.video.callback)
        turn("Kamera wechseln", "swap")
        first(true)
        assertFalse(call.camera.sending)
        first(false)
        assertTrue(call.camera.active)
        advance(10100)
        assertFalse(call.camera.active)
        peer.video.callback?.invoke(true)
        assertFalse(call.camera.sending)
        assertTrue(peer.mic)
        assertEquals(0, ends)
    }

    @Test fun earlierAudioModelsNeverAttachVideo() {
        begin(s = Speech(model = "gpt-live-1.1-codex"))
        attachCamera()
        assertFalse(peer.video.requested)
        turn("Kamera an")
        assertEquals(0, peer.video.starts)
        assertTrue(peer.mic)
    }

    @Test fun apiSwitchWaitsForFinalWordsAndDoesNotNeedADelegation() {
        begin(subscription = false)
        Talk.chooseProject("free")
        api.fetchProjects = { api.catalog().copy(projects = api.catalog().projects + Project("lab", "Webshop Labor")) }
        apiDelta("Wechsle zu Webshop")
        advance(700)
        assertEquals("free", Talk.projectId)
        apiDelta(" Labor")
        advance(1200)
        until { Talk.projectId == "lab" }
        call.event("""{"type":"session.delegation.created","delegation":{"id":"q","target":"client","type":"delegation"}}""")
        advance(2500)
        assertTrue(api.submitted.isEmpty())
    }

    @Test fun unknownSpokenDestinationIsResolvedLocallyBeforeTheFirstMessage() {
        begin(direct = true)
        val old = api.jobs.first()
        Talk.selectThread(old)
        Talk.newSideJob()
        call.jobs.accepted(Dispatch(old.id, old.runId, "OK", true), old.title, Talk.current)
        val gate = java.util.concurrent.CountDownLatch(1)
        api.fetchProjects = {
            gate.await(3, java.util.concurrent.TimeUnit.SECONDS)
            api.catalog().copy(projects = api.catalog().projects + Project("learn", "Learning"))
        }
        delegate()
        turn("Wechsle zu Learning.")
        advance(120)
        call.submit("Noch vor der Bestätigung")
        gate.countDown()
        until { Talk.projectId == "learn" }
        assertFalse(Talk.sideNext)
        assertNull(Talk.target)
        assertNull(Talk.mainId)
        assertEquals(1, call.jobs.size)
        assertTrue(api.submitted.isEmpty())
        turn("Plane eine Lektion", "lesson")
        advance(120)
        until { api.submitted.isNotEmpty() }
        val (selection, message) = api.submitted.single()
        assertEquals("learn", selection.projectId)
        assertEquals("project", selection.threadMode)
        assertNull(selection.threadId)
        assertEquals("Plane eine Lektion", message)
    }

    @Test fun ambiguousOfflineAndLateSwitchesCannotDispatchOrUndoAManualChoice() {
        begin(direct = true)
        api.fetchProjects = { throw java.io.IOException("offline") }
        call.submit("Wechsle zu Learning")
        until { call.hint.contains("nicht erreichbar") }
        api.fetchProjects = { api.catalog().copy(projects = api.catalog().projects +
            listOf(Project("a", "Learning"), Project("b", "Learn-ing"))) }
        call.submit("Learning")
        until { call.hint.contains("Mehrere Projekte") }
        call.submit("Nicht vorhanden")
        until { call.hint.contains("nicht gefunden") }
        assertEquals("personal", Talk.projectId)
        api.fetchProjects = { api.catalog().copy(projects = api.catalog().projects + Project("lab", "Labor")) }
        call.submit("Wechsle zu Labor")
        Talk.chooseProject("shop")
        until { Talk.catalog?.projects?.any { it.id == "lab" } == true }
        assertEquals("shop", Talk.current.projectId)
        assertTrue(api.submitted.isEmpty())
        assertNull(ProjectSwitch.requested("Wechsle zu Branch main", Talk.catalog))
    }

    @Test fun spokenSwitchUsesThePickerAndNeverLaunchesATask() {
        begin(direct = true)
        val start = Talk.startProject
        Talk.selectThread(api.jobs.first())
        turn("Wechsle bitte ins Projekt Web Shop.")
        delegate()
        advance(200)
        assertEquals("shop", Talk.projectId)
        assertNull(Talk.target)
        assertEquals(start, Talk.startProject)
        assertTrue(api.submitted.isEmpty())
        turn("Prüfe den Build", "next")
        advance(100)
        until { api.submitted.isNotEmpty() }
        assertEquals("shop", api.submitted.single().first.projectId)
    }

    @Test fun switchFromFreeConversationCanAskForTheName() {
        begin()
        Talk.chooseProject("free")
        turn("Ich möchte in ein anderes Projekt wechseln.")
        advance(100)
        assertEquals("free", Talk.projectId)
        val oldCatalog = api.catalog().copy(projects = listOf(Project("legacy", "t3talk")))
        assertEquals("legacy", ProjectSwitch.matches("T drei Talk", oldCatalog).single().id)
        turn("Purple Prompt", "next")
        advance(100)
        assertEquals("talk", Talk.projectId)
        turn("Wechsle zum Projekt Unbekannt", "missing")
        advance(100)
        assertEquals("talk", Talk.projectId)
        assertTrue(api.submitted.isEmpty())
        assertNull(ProjectSwitch.requested("Prüfe den Build im Projekt Webshop", Talk.catalog))
        assertNull(ProjectSwitch.requested("Geh auf die Webseite", Talk.catalog))
        assertEquals(2, ProjectSwitch.matches("Webshop", api.catalog().copy(
            projects = listOf(Project("a", "web-shop"), Project("b", "Web Shop")))).size)
    }

    @Test fun notificationTracksCallWorkAndRedactsPrivateContent() {
        begin()
        val service = org.robolectric.Robolectric.buildService(CallService::class.java).create().get()
        val job = api.jobs.first()
        val key = call.jobs.accepted(Dispatch(job.id, job.runId, "OK", true), job.title, Talk.current)
        call.jobs.observed(key, job.copy(activity = listOf(ActivityLine("secret", "", "file_edit", status = "running"))))
        val notice = service.notification()
        assertEquals(android.app.Notification.VISIBILITY_PRIVATE, notice.visibility)
        val text = notice.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(text.contains(job.title))
        assertTrue(text.contains("Ändert Dateien"))
        assertTrue(text.contains(job.model))
        assertFalse(text.contains("secret"))
        assertEquals("1 läuft", notice.publicVersion.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        call.jobs.observed(key, job.copy(waiting = true, question = "Geheim"))
        assertTrue(CallNotice.current().line.contains("Rückfrage"))
        assertFalse(CallNotice.current().details.contains("Geheim"))
        call.jobs.observed(key, job.copy(status = "completed"))
        assertEquals("1 fertig", CallNotice.current().summary)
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

    @Test fun liveUpgradeKeepsSpeakingPreferencesAndLaterModelChoices() {
        for (old in listOf("gpt-live-1.1", "gpt-live-1.1-codex")) {
            val models = listOf(LIVE_12, old)
            val s = Speech.read("""{"model":"$old","style":"calm","pace":"slow","language":"de-AT"}""", models)
            assertEquals(LIVE_12, s.model)
            assertEquals("calm", s.style)
            assertEquals("slow", s.pace)
            assertEquals("de-AT", s.language)
            assertEquals("medium", s.forSession().getString("eagerness"))
            val alternate = s.copy(model = old, eagerness = "low")
            assertFalse(alternate.forSession().has("eagerness"))
            assertEquals(alternate, Speech.read(alternate.save(), models))
            assertEquals(old, Speech.read(s.save(), listOf(old)).model)
            assertEquals("medium", Speech.read("""{"eagerness":"bogus"}""", models).eagerness)
            val mandarin = s.copy(language = "zh", eagerness = "high")
            assertEquals(mandarin, Speech.read(mandarin.save(), models))
            assertEquals("de", Speech.read(mandarin.save(), listOf(old)).language)
        }
        assertEquals("gpt-live-1", Speech.read("""{"model":"gpt-live-1"}""", listOf(LIVE_12, "gpt-live-1")).model)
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
        assertEquals("Ich antworte", call.status)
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
            if (call.finishing) {
                assertEquals(before, ends)
                assertFalse(peer.mic)
                call.playback(.52f)
            }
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
        assertTrue(call.finishing)
        assertEquals(0, ends)
        call.playback(.36f)
        advance(1500)
        assertEquals(1,ends)
    }

    @Test fun farewellWaitsForActualPlayoutAfterTheSpokenTranscriptAndDrainsTheTail() {
        begin(direct = true)
        delta("Danke, tschüss!")
        turn("Danke, tschüss!")
        assertFalse(peer.mic)
        assertFalse(call.listening)
        call.toggleMute()
        assertFalse(peer.mic)
        delegate()
        advance(760)
        assertEquals(1, peer.outbound.count { it.optString("channel") == "speakable" })
        delta("Tschüss, bis später!", false)
        advance(2100)
        assertEquals(0, ends)
        repeat(20) {
            call.playback(.4f)
            advance(115)
        }
        advance(460)
        assertEquals(0, ends)
        call.playback(.23f)
        advance(820)
        assertEquals(0, ends)
        advance(220)
        assertEquals(1, ends)
        assertTrue(api.submitted.isEmpty())
        assertEquals("session.close", JSONObject(requireNotNull(peer.closed)).getString("type"))
    }

    @Test fun spontaneousGoodbyeIsNeverSpokenTwiceEvenWhenTurnDoneIsLate() {
        begin(direct = true)
        delta("Tschüss!")
        advance(70)
        delta("Bis bald!", false)
        call.playback(.5f)
        advance(100)
        turn("Tschüss!")
        advance(700)
        assertEquals(0, ends)
        assertTrue(peer.outbound.isEmpty())
        call.playback(.20f)
        advance(1100)
        assertEquals(1, ends)
        assertTrue(api.submitted.isEmpty())
    }

    @Test fun farewellYieldsToNavigationAndAnExplicitEndStaysImmediate() {
        begin()
        turn("Tschüss!")
        call.navigation(true)
        advance(6000)
        assertEquals(0, ends)
        assertTrue(peer.outbound.isEmpty())
        call.navigation(false)
        assertFalse(peer.mic)
        advance(800)
        assertEquals(1, peer.outbound.size)
        call.playback(.5f)
        advance(1350)
        assertEquals(1, ends)
        for (command in listOf("Leg bitte auf!", "Sofort auflegen", "Beende das Gespräch.", "Hang up")) {
            begin(direct = true)
            val before = ends
            turn(command)
            assertEquals(command, before + 1, ends)
            assertTrue(api.submitted.isEmpty())
        }
    }

    @Test fun projectModeForwardsContentAcrossCallsNoProjectStaysConversational() {
        api = DemoApi()
        withCatalog(api)
        peer = DemoPeer()
        call = peer.newCall(api)
        Talk.call = call
        call.start()
        until { call.listening }
        turn("Was war die letzte Entscheidung in meinem Projekt?")
        advance(650)
        until { api.submitted.size == 1 }
        assertEquals("project", api.submitted[0].first.threadMode)
        assertTrue(call.directMode)
        Talk.projectId = "free"
        call.targetChanged()
        assertFalse(call.directMode)
        turn("Erzähl mir eine Geschichte.", "free")
        advance(750)
        assertEquals(1, api.submitted.size)
        Talk.projectId = "talk"
        call.targetChanged()
        Talk.newSideJob()
        turn("Prüfe inzwischen den Build.", "side")
        advance(600)
        until { api.submitted.size == 2 }
        assertEquals("side", api.submitted[1].first.threadMode)
        assertEquals("talk", api.submitted[1].first.projectId)
        turn("Wie war die letzte Entscheidung?", "back")
        advance(620)
        until { api.submitted.size == 3 }
        assertEquals("project", api.submitted[2].first.threadMode)
        assertEquals("talk", api.submitted[2].first.projectId)
        assertNotEquals(api.conversations[0], api.conversations[2])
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

    @Test fun bothLiveTransportsKeepTheWholeRequestWhileTheTaskGetsAClarifiedHeading() {
        val request = "Wurde das, äh, der Bericht von Mond-Falten erstellt? Für den Export."
        for (subscription in listOf(true, false)) {
            begin(subscription, direct = true)
            // A paired service from before this fix can return the raw first sentence.
            api.receiptSubject = request.substringBefore('?') + "?"
            val plan = ActivityLine("Ich prüfe, ob der PDF-Bericht erstellt wurde.", "",
                "assistant_message", status = "completed")
            api.result = api.jobs.first().copy(activity = listOf(plan))
            if (subscription) {
                delta("Wurde das")
                delegate()
                turn(request)
                delegate("replay")
            } else {
                apiDelta(request.substringBefore('?'))
                apiDelta("?" + request.substringAfter('?'))
                call.event("""{"type":"session.delegation.created","delegation":{"id":"d","target":"client"}}""")
            }
            advance(1000)
            until { call.jobs.entries.singleOrNull()?.taskTitle == "Wurde der PDF-Bericht erstellt?" }
            assertEquals(listOf(request), api.submitted.map { it.second })
            assertFalse(CallNotice.current().details.contains("Mond-Falten"))
            call.close()
        }
    }

    @Test fun aHandoffWithoutTurnIdAndDirectFallbackCannotDuplicateWork() {
        for (lag in listOf(25L, 560L, 2250L)) {
            begin(direct = true)
            delta("Bitte prüfe den Kalender.")
            delegate("anonymous", "")
            advance(lag)
            turn("Bitte prüfe den Kalender.")
            advance(800)
            delegate("replayed", "")
            advance(2100)
            until { api.submitted.isNotEmpty() && call.jobs.size == 1 }
            assertEquals(1, api.submitted.size)
            delta("Und jetzt die Termine morgen.")
            turn("Und jetzt die Termine morgen.", "user2")
            advance(650)
            until { api.submitted.size >= 2 }
            assertEquals(listOf("Bitte prüfe den Kalender.", "Und jetzt die Termine morgen."), api.submitted.map { it.second })
            call.close()
        }
    }

    @Test fun earlyHandoffsWaitForLongSpeechAndUseTheFinalTranscript() {
        begin()
        delta("Schau mal")
        delegate()
        for (part in listOf(" bitte nach", " ob wir", " im Sommer", " dort sind", " und ruf", " den Kalender ab")) {
            advance(790)
            delta(part)
            assertTrue(api.submitted.isEmpty())
        }
        val final = "Schau mal bitte nach, ob wir im Sommer dort sind, und ruf den Kalender ab."
        turn(final)
        advance(400)
        until { api.submitted.isNotEmpty() }
        assertEquals(final, api.submitted.single().second)
    }

    @Test fun subscriptionWaitsForFinalWordsBeforeTreatingAFarewellAsACommand() {
        begin()
        delta("Tschüss")
        advance(1700)
        assertEquals(0, ends)
        delta(" sagt man im Norden.")
        turn("Tschüss sagt man im Norden.")
        assertEquals(0, ends)
        turn("Tschüss!", "user2")
        assertTrue(call.finishing)
        assertEquals(0, ends)
        advance(5500)
        assertEquals(1, ends)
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

    @Test fun aNewerRunInTheSameThreadDoesNotHideTheOriginalResult() {
        begin()
        val job = api.jobs.first()
        val key = call.jobs.accepted(Dispatch(job.id, job.runId, job.title, true), job.title, Talk.current)
        assertTrue(call.jobs.missing(listOf(job)).isEmpty())
        val later = listOf(job.copy(runId = "other", status = "completed"))
        call.jobs.refresh(later)
        assertEquals(listOf(key), call.jobs.missing(later))
        assertEquals("1 läuft", call.jobs.summary)
        call.jobs.observed(key, job.copy(status = "completed"))
        assertTrue(call.jobs.missing(later).isEmpty())
        assertEquals("1 fertig", call.jobs.summary)
    }

    @Test fun pendingQuestionsAndBlockedParentsOccupyExactlyOneCategory() {
        begin()
        val job = api.jobs.first()
        val key = call.jobs.accepted(Dispatch(job.id, job.runId, job.title, true), job.title, Talk.current)
        for (row in listOf(job.copy(status = "idle", waiting = true), job.copy(blocked = true), job.copy(status = "queued"))) {
            call.jobs.observed(key, row)
            assertEquals("1 wartet", call.jobs.summary)
            assertTrue(row.live)
        }
        call.jobs.observed(key, job.copy(status = "failed", waiting = true))
        assertEquals("1 fehlgeschlagen", call.jobs.summary)
        call.jobs.unavailable(key)
        assertEquals("1 ungeklärt", call.jobs.summary)
        call.jobs.refresh(listOf(job.copy(status = "completed")))
        assertEquals("1 fertig", call.jobs.summary)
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

    @Test fun apiCameraDelegatesActionableRequestsAndFollowUpsWithCameraContext() {
        begin(subscription = false, direct = true)
        attachCamera()
        apiDelta("Kamera an.")
        advance(1250)
        assertTrue(call.camera.active)
        // Pure visual question stays local (never dispatched to T3).
        apiDelta("Was steht auf dem Schild?")
        call.event("""{"type":"session.delegation.created","delegation":{"id":"d_vis","target":"client","type":"delegation"}}""")
        advance(1500)
        assertTrue(api.submitted.isEmpty())

        // Camera Q&A populates local visual context.
        apiDelta("Was ist das für ein Bier?")
        advance(200)
        apiOutputDelta("Das ist Rothaus Tannenzäpfle.")
        advance(1300)
        // Follow-up website request WITHOUT saying "T3," must delegate with Rothaus context.
        apiDelta("Kannst du die Webseite des Herstellers aufrufen?")
        call.event("""{"type":"session.delegation.created","delegation":{"id":"d_web","target":"client","type":"delegation"}}""")
        advance(1500)
        until { api.submitted.size == 1 }
        assertEquals("Kannst du die Webseite des Herstellers aufrufen?", api.submitted[0].second)
        assertTrue("Expected camera context, got: ${api.contexts[0]}", api.contexts[0].contains("Rothaus Tannenzäpfle"))
        assertFalse("Trailing user request should not duplicate in context", api.contexts[0].contains("Webseite des Herstellers"))

        // Bare confirmation right after turning camera off still carries the new camera exchange.
        apiDelta("Was für eine Flasche ist das?")
        advance(200)
        apiOutputDelta("Das ist eine Flasche Rothaus Tannenzäpfle.")
        advance(1300)
        apiDelta("Kamera aus.")
        advance(1250)
        assertFalse(call.camera.active)
        apiDelta("Ja")
        call.event("""{"type":"session.delegation.created","delegation":{"id":"d_yes","target":"client","type":"delegation"}}""")
        advance(1500)
        until { api.submitted.size == 2 }
        assertEquals("Ja", api.submitted[1].second)
        assertTrue("Expected Rothaus context after camera off, got: ${api.contexts[1]}",
            api.contexts[1].contains("Rothaus Tannenzäpfle"))
    }

    @Test fun asyncTitleRefinerUpdatesRunTitleAndProtectsCredentials() {
        var calls = 0
        begin(subscription = false, direct = true, refiner = { msg, _ ->
            calls++
            if (msg.contains("Passwort")) "SHOULD_NOT_RUN" else "Rothaus-Webseite aufrufen"
        })
        api.receiptSubject = "Ja"
        call.submit("Ja", direct = true)
        until { call.jobs.size == 1 && call.jobs.entries.single().taskTitle == "Rothaus-Webseite aufrufen" }
        assertEquals(1, calls)

        api.receiptSubject = "Zugangsdaten"
        call.submit("Mein Passwort ist Wolke.", target = Selection("personal", null, "two"), direct = true)
        until { call.jobs.size == 2 }
        advance(200)
        assertEquals(1, calls)
        assertEquals("Zugangsdaten", call.jobs.entries.first().taskTitle)
    }

    @Test fun projectSwitchHandlesTrailingProjectNaturalVerbsAndSttFuzzyMatch() {
        begin(subscription = false, direct = true)
        val extra = api.catalog().copy(
            projects = api.catalog().projects + Project("wichtel", "weihnachtswichtel"),
        )
        Talk.catalog = extra
        api.fetchProjects = { extra }

        val phrases = listOf(
            "Wechsle zum Weihnachtswichtel-Projekt",
            "Wechsel ich zu Weihnachts-Ich-Spiel-Projekt",
            "Kannst du bitte auf das Weihnachtswichtel Projekt umschalten?",
            "Kannst du auf Weihnachtswichtel umswitchen?",
            "Switch to weihnachtswichtel project",
        )
        for (phrase in phrases) {
            val requested = ProjectSwitch.requested(phrase, extra)
            assertNotNull("Expected switch request for '$phrase'", requested)
            val matched = ProjectSwitch.matches(requested!!, extra)
            assertEquals("Expected unique match for '$phrase' (extracted='$requested')",
                listOf("wichtel"), matched.map { it.id })
        }
        assertEquals(listOf("wichtel"), ProjectSwitch.matches("Das Weihnachtswichtel-Projekt", extra).map { it.id })

        // Negatives remain untouched.
        assertNull(ProjectSwitch.requested("Wechsle zu Branch main", extra))
        assertNull(ProjectSwitch.requested("Geh auf die Webseite", extra))
        assertNull(ProjectSwitch.requested("Prüfe den Build im Projekt Webshop", extra))
        assertTrue(ProjectSwitch.matches("Unbekannt", extra).isEmpty())

        // Full LiveCall API-mode switch using the exact real-phone STT transcript.
        Talk.chooseProject("personal")
        apiDelta("Wechsel ich zu Weihnachts-Ich-Spiel-Projekt")
        advance(1250)
        until { Talk.projectId == "wichtel" }
        assertTrue("Voice switch must not dispatch a T3 job", api.submitted.isEmpty())
    }

    @Test fun shortFollowUpPassesPriorContextToTitleRefinerWithoutLeakingItToT3() {
        var refinerMsg = ""
        var refinerCtx = ""
        begin(subscription = false, direct = true, refiner = { msg, ctx ->
            refinerMsg = msg
            refinerCtx = ctx
            if (msg.contains("Montag")) "Termine am Montag" else "Termine für morgen"
        })
        apiDelta("Hallo, welche Termine habe ich morgen")
        advance(1250)
        call.submit("Hallo, welche Termine habe ich morgen", direct = true)
        until { api.submitted.size == 1 }
        assertEquals("", api.contexts[0])

        apiDelta("? Und am Montag")
        advance(1250)
        call.submit("? Und am Montag", target = Selection("personal", null, "two"), direct = true)
        until { api.submitted.size == 2 && refinerMsg == "? Und am Montag" }
        assertEquals("T3 direct context must stay empty for non-camera follow-up", "", api.contexts[1])
        assertTrue("Title refiner should receive prior turn context, got: $refinerCtx",
            refinerCtx.contains("welche Termine habe ich morgen"))
        assertEquals("Termine am Montag", call.jobs.entries.first().taskTitle)
    }

    @Test fun completedRunTriggersTitleRegenerationOnceAndSkipsCredentials() {
        begin(subscription = false, direct = true)
        val completedOne = api.jobs.first { it.id == "one" }.copy(status = "completed")
        api.result = completedOne
        call.submit("Erstelle eine Schatzkarte.", direct = true)
        until { api.regenerated.size == 1 }
        assertEquals(listOf("one"), api.regenerated.toList())

        val completedTwo = api.jobs.first { it.id == "two" }.copy(status = "completed")
        api.result = completedTwo
        api.receiptSubject = "Zugangsdaten"
        call.submit("Mein Passwort ist geheim.", target = Selection("shop", null, "two"), direct = true)
        until { call.jobs.entries.any { it.id == "two" && !it.live } }
        advance(200)
        assertEquals(listOf("one"), api.regenerated.toList())
    }

    @Test fun apiFarewellWorksAfterPriorUserSpeechWithoutAssistantTurnAndWithEsszett() {
        // 1. Consecutive user turns with no assistant output in between + German ß spelling.
        begin(subscription = false, direct = true)
        apiDelta("Puppenhaus erstmal geheim sein. Die sollen sich da entlang hangeln")
        advance(1300)
        apiDelta("Tschüß!")
        advance(1300)
        assertTrue("Expected farewell to start after prior user speech + Tschüß", call.finishing)
        call.playback(.4f)
        advance(1500)
        assertEquals(1, ends)
        assertTrue(api.submitted.isEmpty())
        assertEquals("session.close", JSONObject(requireNotNull(peer.closed)).getString("type"))

        // 2. Natural farewell phrases including reset right after assistant output (< 1150ms).
        for (phrase in listOf("Danke dir, tschüss Purple Prompt!", "Bis morgen!", "Gute Nacht!", "Tschö!")) {
            val before = ends
            begin(subscription = false, direct = true)
            apiDelta("Kurze Frage")
            advance(200)
            apiOutputDelta("Alles klar!")
            advance(150) // Shorter than COMMAND_PAUSE; assistant turn must still reset utterance.
            apiDelta(phrase)
            advance(1300)
            assertTrue("Expected farewell for '$phrase'", call.finishing)
            call.playback(.4f)
            advance(1500)
            assertEquals("Expected hang-up for '$phrase'", before + 1, ends)
            assertTrue(api.submitted.isEmpty())
        }

        // 3. Non-farewell mentions must never hang up.
        val beforeNeg = ends
        begin(subscription = false, direct = true)
        apiDelta("Wie sagt man Tschüß auf Englisch?")
        advance(1400)
        apiDelta("Tschüß ist unser Stichwort")
        advance(1400)
        assertFalse(call.finishing)
        assertEquals(beforeNeg, ends)
    }

    @Test fun failedSwitchSharesProjectListHandlesListQuestionsAndCancelsNaturally() {
        begin(subscription = false, direct = true)
        val extra = api.catalog().copy(
            projects = api.catalog().projects + listOf(
                Project("wichtel", "weihnachtswichtel"),
                Project("kids", "kids"),
            ),
        )
        Talk.catalog = extra
        api.fetchProjects = { extra }
        Talk.chooseProject("personal")

        // 1. Failed switch shares available project names in spoken feedback.
        call.submit("Wechsle zu Unbekannt")
        until { call.hint.contains("nicht gefunden") }
        val notFoundFrame = peer.outbound.last().toString()
        assertTrue("Expected available project names in feedback: $notFoundFrame",
            notFoundFrame.contains("Weihnachtswichtel") && notFoundFrame.contains("Webshop"))

        // 2. Asking for the project list while awaiting a switch must NOT say "nicht gefunden"
        //    and must keep awaitingProject active so naming a project next switches immediately.
        val beforeList = peer.outbound.size
        call.submit("Welche Projekte gibt es denn?")
        until { peer.outbound.size > beforeList }
        val listReply = peer.outbound.last().toString()
        assertFalse("List query while awaiting must not fail as unknown project: $listReply",
            listReply.contains("nicht gefunden"))
        assertTrue("Expected project names in list reply: $listReply",
            listReply.contains("Weihnachtswichtel") && listReply.contains("Kids"))

        val beforeList2 = peer.outbound.size
        call.submit("Hast du eine Projektliste?")
        until { peer.outbound.size > beforeList2 }
        assertTrue(peer.outbound.last().toString().contains("Weihnachtswichtel"))

        call.submit("Weihnachtswichtel")
        until { Talk.projectId == "wichtel" }
        assertTrue(api.submitted.isEmpty())

        // 3. Natural cancel phrases exit awaitingProject cleanly.
        for (cancelPhrase in listOf("Lass mal", "Bleib hier")) {
            call.submit("Wechsle zu Unbekannt")
            until { call.hint.contains("nicht gefunden") }
            val beforeCancel = peer.outbound.size
            call.submit(cancelPhrase)
            until { peer.outbound.size > beforeCancel }
            assertTrue("Expected cancel confirmation for '$cancelPhrase'",
                peer.outbound.last().toString().contains("abgebrochen"))
            assertEquals("wichtel", Talk.projectId)
            assertTrue(api.submitted.isEmpty())
        }
    }

    @Test fun apiModeAnswersProjectListWithoutDelegateAndHandlesCompoundsSubstringsAndStalePrefix() {
        begin(subscription = false, direct = true)
        val extra = api.catalog().copy(
            projects = api.catalog().projects + listOf(
                Project("wichtel", "weihnachtswichtel"),
                Project("kids", "kids"),
            ),
        )
        Talk.catalog = extra
        api.fetchProjects = { extra }
        Talk.chooseProject("personal")

        // Compound "...projekt", unique substring, No Project / Kein Projekt, and greetings.
        for ((phrase, expectedId) in listOf(
            "Wechsle zum Weihnachtswichtelprojekt" to "wichtel",
            "Wechsle zum Kidsprojekt" to "kids",
            "Wechsle zu Wichtel" to "wichtel",
            "Wechsle zu No Project" to "free",
            "Wechsle zu Kein Projekt" to "free",
            "Switch to no project" to "free",
            "Hallo, wechsle zu Weihnachtswichtel" to "wichtel",
            "Gehen wir mal ins Kids Projekt rüber" to "kids",
        )) {
            val extracted = ProjectSwitch.requested(phrase, extra)
            assertNotNull("Expected switch request for '$phrase'", extracted)
            val matched = ProjectSwitch.matches(extracted!!, extra)
            assertEquals("Expected '$expectedId' for '$phrase' (extracted='$extracted')",
                listOf(expectedId), matched.map { it.id })
        }

        // Un-delegated API-mode project-list question responds directly without launching a task.
        val beforeOut = peer.outbound.size
        apiDelta("Hast du eine Projektliste?")
        advance(1250)
        until { peer.outbound.size > beforeOut }
        val reply = peer.outbound.last().toString()
        assertTrue("Expected project list in API reply: $reply",
            reply.contains("Weihnachtswichtel") && reply.contains("Kids"))
        assertTrue(api.submitted.isEmpty())

        // Stale un-delegated "Hallo" prefix before Delegate on a project switch still switches.
        apiDelta("Hallo")
        advance(100)
        apiOutputDelta("Hallo!")
        advance(100)
        apiDelta("Wechsle zu Weihnachtswichtel")
        call.event("""{"type":"session.delegation.created","delegation":{"id":"d-sw","target":"client"}}""")
        advance(1300)
        until { Talk.projectId == "wichtel" }
        assertTrue("Stale prefix must not dispatch a T3 task", api.submitted.isEmpty())
    }
}
