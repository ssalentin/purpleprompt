package dev.t3talk.direct

import android.os.CancellationSignal
import dev.t3talk.*
import dev.t3talk.security.DeviceCredentials
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DirectApiTest {
    private val device = DeviceCredentials("https://t3.example/mcp", "secret-for-tests-1234", true)

    private class State : DirectStore {
        val fields = mutableMapOf<String, String>()
        override fun read(name: String) = fields[name]
        override fun write(name: String, data: String?) {
            if (data == null) fields.remove(name) else fields[name] = data
        }
        override fun clear() { fields.clear() }
    }

    private val state = State()
    private val scheduled = ArrayDeque<() -> Unit>()
    private val calls = CopyOnWriteArrayList<Pair<String, JSONObject>>()
    private val projects = mutableMapOf("p" to "personal-assistant", "shop" to "Webshop", "free" to "No project")
    private val jobs = mutableMapOf<String, JSONObject>()
    private var questions = JSONArray()
    private var writes = 0
    private var now = 1_798_000_000_000L
    private var revoked = false
    private fun args(name: String) = calls.filter { it.first == name }.map { it.second }
    private fun tick() = scheduled.removeFirst()()
    private val mcp = object : DirectTransport {
        override fun call(name: String, args: JSONObject, cancel: CancellationSignal?): JSONObject {
            calls.add(name to JSONObject(args.toString()))
            val thread = args.string("threadId")
            return when (name) {
                "t3_project_list" -> obj("projects" to JSONArray(projects.map { obj("id" to it.key, "title" to it.value) }))
                "orchestrator_capabilities" -> JSONObject("""{"runtimeMode":"full-access","providers":[
                    {"canRunChildTask":true,"providerInstanceId":"owner","models":[{"id":"model",
                      "options":[{"id":"thought_level","values":["high","xhigh"],"default":"high"}]}]}]}""")
                "t3_thread_launch" -> {
                    val id = "voice-" + ++writes
                    val item = obj("threadId" to id, "title" to args.getString("title"), "projectId" to args.getString("projectId"),
                        "status" to "completed", "latestRunId" to "run-$id", "runCount" to 1)
                    jobs[id] = item
                    obj("threadId" to id, "runId" to item.getString("latestRunId"))
                }
                "t3_thread_send" -> {
                    ++writes
                    obj("runId" to "follow-" + writes, "delivery" to "started")
                }
                "t3_thread_list" -> obj("threads" to JSONArray(jobs.values.filter {
                    !args.has("statuses") && (args.isNull("settled") || args.optBoolean("settled") == it.optBoolean("settled"))
                }), "total" to jobs.size)
                "t3_thread_read" -> {
                    val item = jobs.getValue(checkNotNull(thread))
                    val run = item.getString("latestRunId")
                    obj("thread" to item, "recentRuns" to JSONArray().put(obj("runId" to run, "status" to "completed")),
                        "items" to JSONArray()
                            .put(obj("itemId" to "u", "runId" to run, "type" to "user_message", "text" to "Hallo"))
                            .put(obj("itemId" to "h", "runId" to run, "type" to "command_execution", "text" to "private command"))
                            .put(obj("itemId" to "a", "runId" to run, "type" to "assistant_message", "text" to "**Zwölf** Uhr.")))
                }
                "t3_pending_request" -> when (args.string("action")) {
                    "list" -> obj("requestIds" to JSONArray().put("q"))
                    "read" -> obj("questions" to questions, "requestId" to "q")
                    "respond" -> obj("saved" to true)
                    else -> error("invalid question operation")
                }
                "t3_thread_interrupt" -> obj("status" to "interrupt_requested")
                "t3_thread_organize" -> {
                    assertEquals("settle", args.string("action"))
                    jobs.getValue(checkNotNull(thread)).put("settled", true)
                    obj("status" to "ok")
                }
                else -> error("unexpected tool " + name)
            }
        }
    }

    private var scheduler = DirectSettler(state, mcp, T3Records(mcp), { now }) { _, task -> scheduled.add(task) }
    private fun client() = DirectApi(device, state, mcp, { revoked = true }, settle = scheduler)
    private var api = client()
    private val home = Selection("p", null, autoSettle = "lookups", threadMode = "project")
    private fun send(message: String, target: Selection = home, session: String = "current", key: String = id(), context: String = "") =
        api.dispatch(session, key, target, message, context, true)
    private fun restart() {
        scheduler.stop()
        scheduled.clear()
        scheduler = DirectSettler(state, mcp, T3Records(mcp), { now }) { _, task -> scheduled.add(task) }
        api = client()
        api.catalog()
    }

    @Test fun refreshedProjectGetsItsOwnMainWithoutReusingThePreviousThread() {
        val old = send("Prüfe die App")
        projects["learn"] = "Learning"
        assertEquals("Learning", api.freshCatalog().project("learn"))
        val first = send("Plane die Lektion", home.copy(projectId = "learn"), session = "new")
        assertNotEquals(old.id, first.id)
        assertEquals("learn", args("t3_thread_launch").last().string("projectId"))
        assertEquals("Plane die Lektion", args("t3_thread_launch").last().string("message"))
        assertEquals(old.id, api.catalog().mainThreads?.get("p"))
        assertEquals(first.id, api.catalog().mainThreads?.get("learn"))
    }

    @Test fun diagnosticsOnlyReadProjects() {
        assertEquals("android", client().checkAccess())
        assertEquals(listOf("t3_project_list"), calls.map { it.first })
        assertTrue(state.fields.isEmpty())
        assertTrue(scheduled.isEmpty())
    }

    @Test fun directStatusAndFollowupsNeedNoThread() {
        val c = api.catalog()
        assertEquals("android", c.mode)
        assertEquals("full-access", c.access)
        assertEquals("p", c.defaultProject)
        for (speech in listOf("Wie viele Threads laufen gerade in T3?", "Und welche laufen gerade?",
            "Welche Projekte gibt es in T3?", "Welche Modelle gibt es in T3?")) {
            val answer = send(speech)
            assertFalse(speech, answer.watching)
            assertEquals(speech, "mcp", answer.source)
        }
        assertEquals(0, writes)
        assertTrue(state.fields.isEmpty())
    }

    @Test fun sameSpokenSubjectsAsTheGateway() {
        val source = checkNotNull(javaClass.getResourceAsStream("/task-titles.json"))
        val cases = JSONArray(source.bufferedReader().use { it.readText() })
        for (i in 0 until cases.length()) {
            val row = cases.getJSONArray(i)
            val message = row.getString(0)
            assertEquals(message, row.getString(1), taskSubject(message, "Personal Assistant"))
        }
    }

    @Test fun sameCallHeadingsAsTheGateway() {
        val source = checkNotNull(javaClass.getResourceAsStream("/call-headings.json"))
        val cases = JSONArray(source.bufferedReader().use { it.readText() })
        for (i in 0 until cases.length()) {
            val row = cases.getJSONArray(i)
            val message = row.getString(0)
            assertEquals(message, row.getString(1), callHeading(message))
        }
    }

    @Test fun aRestartChangesOnlyTheDisplayedSubjectOfBothNewAndExistingThreads() {
        val message = "Wurden schon die, ähm, der Bericht von Mond-Falten erstellt? Für den Export."
        val first = send(message)
        assertEquals("Bericht prüfen", first.title)
        assertEquals("Bericht prüfen", first.subject)
        assertEquals(message, args("t3_thread_launch").single().string("message"))
        val next = send(message)
        assertEquals(first.id, next.id)
        assertEquals("Bericht prüfen", next.subject)
        assertEquals(message, args("t3_thread_send").single().string("message"))
        assertFalse(args("t3_thread_send").single().has("title"))
    }

    @Test fun spokenSubjectsStaySeparateFromTheMainThreadAndFromTheDictation() {
        val message = "Wie lange dauert die Fahrt von Landau nach Berlin?"
        val first = send(message)
        assertEquals(message, first.subject)
        assertEquals("Fahrt von Landau", first.title)
        assertEquals(message, args("t3_thread_launch").single().string("message"))
        val follow = send("Sonst noch Ideen fürs Frühstück?")
        assertEquals(first.id, follow.id)
        assertEquals(first.title, follow.title)
        assertEquals("Sonst noch Ideen fürs Frühstück?", follow.subject)
        val side = send("Was gibt's am Sonntag zum Mittagessen?", home.copy(threadMode = "side"))
        assertEquals("Was gibt's am Sonntag zum Mittagessen?", side.subject)
        assertEquals("Was gibt’s am Sonntag zum Mittagessen?", side.title)
        assertTrue(args("t3_thread_launch").last().getBoolean("generateTitle"))
    }

    @Test fun concurrentLaunchReplayAndSecondConversationRetainProjectAndModel() {
        val agent = api.catalog().models.single().copy(effort = "xhigh")
        val parallel = List(8) { CompletableFuture.supplyAsync { send("Prüfe das Repo.", home.copy(agent = agent), key = "receipt") } }
        val receipts = parallel.map { it.get(4, TimeUnit.SECONDS) }
        assertEquals(1, receipts.toSet().size)
        val first = receipts.first()
        assertTrue(first.main)
        val launch = args("t3_thread_launch").single()
        assertEquals("root", launch.getJSONObject("workspaceStrategy").getString("type"))
        assertEquals("Repo prüfen", launch.string("title"))
        assertTrue(launch.getBoolean("generateTitle"))
        assertEquals("Prüfe das Repo.", launch.string("message"))
        assertEquals("full-access", launch.string("runtimeMode"))
        assertEquals("xhigh", launch.getJSONObject("modelSelection").getJSONObject("options").getString("thought_level"))
        assertTrue(scheduled.isEmpty())
        restart()
        assertEquals(first.id, api.catalog().mainThreads?.get("p"))
        assertEquals(first.id, send("Und führe die Tests aus.", session = "next").id)
        assertEquals("Und führe die Tests aus.", args("t3_thread_send").single().string("message"))
        assertEquals(1, args("t3_thread_launch").size)
        assertFalse(state.fields.toString().contains("Prüfe"))
        assertFalse(state.fields.toString().contains("Tests"))
    }

    @Test fun automaticProjectSideTaskFreeCallAndManualSelectionAreDistinct() {
        val fallback = home.copy(projectId = "auto", fallbackProjectId = "p")
        val other = send("Prüfe den Webshop", fallback)
        assertEquals("shop", other.projectId)
        assertEquals(other.id, send("Mach dort weiter", fallback).id)
        val original = send("Erzeuge einen Bericht.", fallback, "other")
        assertEquals("p", original.projectId)
        val side = send("Schau parallel nach, was heute im Kalender steht.", home)
        assertNotEquals(original.id, side.id)
        assertFalse(side.main)
        assertTrue(args("t3_thread_launch").last().getBoolean("generateTitle"))
        assertEquals(original.id, send("Weiter im Projekt").id)
        val free = home.copy(projectId = "free")
        val general = send("Erzähl mir eine kleine Geschichte.", free)
        assertFalse(general.main)
        assertFalse(args("t3_thread_launch").last().has("workspaceStrategy"))
        assertEquals(general.id, send("Erzähle weiter.", free).id)
        assertNotEquals(general.id, send("Erzähle weiter.", free, "new call").id)
        assertFalse(api.catalog().mainThreads!!.containsKey("free"))
        val selected = home.copy(threadId = side.id)
        assertEquals(side.id, send("Wie viele Threads laufen in T3?", selected).id)
        assertEquals("Wie viele Threads laufen in T3?", args("t3_thread_send").last().string("message"))
        assertEquals(original.id, api.catalog().mainThreads?.get("p"))
        assertThrows(Problem::class.java) { api.setMain("shop", original.id) }
        api.setMain("p", side.id)
        assertEquals(side.id, send("Ein neuer Tag").id)
        api.setMain("p", null)
        assertNotEquals(side.id, send("Anderes Thema").id)
    }

    @Test fun newLookupPersistsIdsAndIsVerifiedTwiceEvenAfterRestart() {
        val lookup = send("Was steht heute im Kalender?", home.copy(threadMode = "side"))
        assertTrue(lookup.autoSettle)
        val pending = checkNotNull(state.fields["pending"])
        assertFalse(pending.contains("Kalender"))
        tick()
        assertEquals(0, args("t3_thread_organize").size)
        restart()
        tick()
        assertEquals(0, args("t3_thread_organize").size)
        tick()
        assertEquals(lookup.id, args("t3_thread_organize").single().string("threadId"))
        assertTrue(scheduled.isEmpty())
        assertNull(state.fields["pending"])
        assertTrue(api.threads(settled = true).jobs.single().settled)
        assertTrue(api.threads(settled = false).jobs.isEmpty())
    }

    @Test fun promptOrPinOrFollowupOrExpiryPreventsSettlement() {
        val side = home.copy(threadMode = "side", autoSettle = "all")
        val a = send("Seitenthread", side)
        tick()
        jobs.getValue(a.id!!).put("pinned", true)
        tick()
        val b = send("Ein weiterer", side)
        send("Weiter", home.copy(threadId = b.id))
        tick()
        val d = send("Nächster Versuch", side)
        jobs.getValue(d.id!!).put("pendingRequestCount", 1)
        tick()
        send("Vierter", side)
        now += 86_400_001L
        restart()
        assertTrue(scheduled.isEmpty())
        assertTrue(args("t3_thread_organize").isEmpty())
    }

    @Test fun markdownHistoryInterruptAndSpokenQuestionAnswersUseStandardTools() {
        val first = send("Schau mal")
        val thread = first.id!!
        val result = api.detail(thread, full = true)
        assertEquals("Zwölf Uhr.", result.text)
        assertEquals("**Zwölf** Uhr.", result.answer)
        assertEquals(listOf("Hallo", "**Zwölf** Uhr."), api.history(thread).messages.map { it.text })
        api.interrupt(result)
        assertTrue(args("t3_thread_interrupt").single().getBoolean("stop"))
        jobs.getValue(thread).put("pendingRequestCount", 1)
        questions = JSONArray("""[{"id":"size","question":"Wie groß?","allowCustomAnswer":false,
          "options":[{"label":"Klein","value":"s"},{"label":"Groß","value":"l"}]},
          {"id":"name","question":"Welcher Name?"}]""")
        assertTrue(send("die zweite").text.contains("Welcher Name?"))
        val response = send("Lou")
        assertTrue(response.watching)
        assertNull(response.subject)
        val reply = args("t3_pending_request").last().getJSONObject("answers")
        assertEquals("l", reply.string("size"))
        assertEquals("Lou", reply.string("name"))
        assertTrue(args("t3_thread_send").isEmpty())
        api.revoke()
        assertTrue(revoked)
        assertTrue(state.fields.isEmpty())
        assertThrows(Problem::class.java) { send("Etwas") }
    }

    @Test fun openAiKeyEnablesDirectGptLiveApiModeAndValidatesBothServices() {
        var lastPath = ""
        val fakeHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                lastPath = req.url.encodedPath
                val body = when (lastPath) {
                    "/v1/models/gpt-live-1.2" -> """{"id":"gpt-live-1.2"}"""
                    "/v1/live/sessions" -> """{"session":{"id":"live_direct"},"transport":{"type":"webrtc","sdp":"v=0\r\na=answer"}}"""
                    else -> """{}"""
                }
                val status = if (lastPath == "/v1/live/sessions") 201 else 200
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(status)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val liveClient = dev.t3talk.live.OpenAiLiveClient("https://api.openai.test", fakeHttp)
        val directApi = DirectApi(
            device = device,
            store = state,
            mcp = mcp,
            logout = { revoked = true },
            settle = scheduler,
            openAiKey = { "sk-proj-fake1234567890123456" },
            liveClient = liveClient,
            standbyIdleSec = { 0 },
            useWarpDcid = { true },
        )
        assertEquals("api", directApi.checkAccess())
        assertEquals("/v1/models/gpt-live-1.2", lastPath)

        val cat = directApi.catalog()
        assertEquals("api", cat.mode)
        assertEquals(48, cat.voices.size)
        assertTrue(cat.liveVideo)
        assertFalse(cat.frameCheck)
        assertEquals(listOf("gpt-live-1.2", "gpt-live-1.1", "gpt-live-1"), cat.liveModels)
        assertEquals(48, directApi.voices("de").voices.size)

        val ans = liveClient.createSession(
            apiKey = "sk-proj-fake1234567890123456",
            sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=video 9 UDP/TLS/RTP/SAVPF 96",
            voice = "nuri",
            direct = false,
            speech = Speech(model = LIVE_12),
            video = true,
            dcid = 4,
            standbyIdleSec = 0,
            cancel = null,
        )
        assertEquals("/v1/live/sessions", lastPath)
        assertTrue(ans.sdp.startsWith("v=0"))
    }

    @Test fun retriesThreadLaunchWithFavoriteModelWhenProjectHasNoDefaultModel() {
        val rawError = JSONObject(
            """{"_tag":"OrchestratorMcpFailure","code":"invalid_request","message":"Pass modelSelection: the project has no default model. orchestrator_capabilities lists providers and models."}""",
        )
        val mapped = T3Transport.parseUpstreamProblem(rawError)
        assertEquals("t3_model_required", mapped.code)

        val launchedArgs = mutableListOf<JSONObject>()
        val retryMcp = object : DirectTransport {
            override fun call(name: String, args: JSONObject, cancel: CancellationSignal?): JSONObject {
                return when (name) {
                    "t3_project_list" -> obj("projects" to JSONArray(projects.map { obj("id" to it.key, "title" to it.value) }))
                    "orchestrator_capabilities" -> JSONObject(
                        """{"runtimeMode":"full-access","providers":[
                          {"canRunChildTask":true,"providerInstanceId":"owner","models":[
                            {"id":"first","label":"First"},
                            {"id":"fav","label":"Favorite","favorite":true}
                          ]}]}""",
                    )
                    "t3_thread_launch" -> {
                        launchedArgs.add(JSONObject(args.toString()))
                        if (args.optJSONObject("modelSelection") == null) throw mapped
                        obj("threadId" to "voice-retry", "runId" to "run-retry")
                    }
                    else -> throw AssertionError("Unexpected MCP call: $name")
                }
            }
        }
        val retryApi = DirectApi(device, state, retryMcp, { revoked = true }, settle = scheduler)
        retryApi.catalog()
        val dispatched = retryApi.dispatch("sess-retry", "key-retry", home, "Prüfe die Aufgabe", "", true)
        assertEquals("voice-retry", dispatched.id)
        assertEquals(2, launchedArgs.size)
        assertNull(launchedArgs[0].optJSONObject("modelSelection"))
        val selected = launchedArgs[1].getJSONObject("modelSelection")
        assertEquals("owner", selected.getString("instanceId"))
        assertEquals("fav", selected.getString("model"))
        assertFalse(selected.has("provider"))
    }

    @Test fun forwardsVoiceAndCameraContextOnBothLaunchAndSend() {
        val ctx = "User: Was ist das für ein Bier?\nAssistant: Das ist Rothaus Tannenzäpfle."
        val first = send("Kannst du die Webseite des Herstellers aufrufen?", context = ctx)
        val launchedMsg = args("t3_thread_launch").single().string("message").orEmpty()
        assertTrue(launchedMsg.contains("Rothaus Tannenzäpfle"))
        assertTrue(launchedMsg.contains("Aktueller Sprachauftrag:\nKannst du die Webseite des Herstellers aufrufen?"))

        val second = send("Ja", context = ctx)
        assertEquals(first.id, second.id)
        val sentMsg = args("t3_thread_send").single().string("message").orEmpty()
        assertTrue(sentMsg.contains("Rothaus Tannenzäpfle"))
        assertTrue(sentMsg.contains("Aktueller Sprachauftrag:\nJa"))

        // Without context, messages stay verbatim.
        send("Prüfe das Repo.", context = "")
        assertEquals("Prüfe das Repo.", args("t3_thread_send").last().string("message"))
    }

    @Test fun appliesDefaultEffortToProjectDefaultModelsOmittedModelsAndFallbackLaunches() {
        val launched = mutableListOf<JSONObject>()
        var searchCalls = 0
        val rawModelRequired = JSONObject(
            """{"_tag":"OrchestratorMcpFailure","code":"invalid_request","message":"Pass modelSelection: the project has no default model. orchestrator_capabilities lists providers and models."}""",
        )
        val modelRequired = T3Transport.parseUpstreamProblem(rawModelRequired)
        val effortMcp = object : DirectTransport {
            override fun call(name: String, args: JSONObject, cancel: CancellationSignal?): JSONObject = when (name) {
                "t3_project_list" -> JSONObject(
                    """{"projects":[
                      {"id":"p-neon","title":"Personal Assistant","defaultModelSelection":{
                        "instanceId":"antigravity","model":"gemini-4-neon",
                        "options":[{"id":"thought_level","value":"medium"},{"id":"extra","value":true}]
                      }},
                      {"id":"p-orch","title":"Webshop","defaultModelSelection":{
                        "instanceId":"antigravity","model":"gemini-pro-orchestrator-neon"
                      }},
                      {"id":"p-omitted","title":"Infra","defaultModelSelection":{
                        "instanceId":"codex","model":"gpt-6.2-astra",
                        "options":[{"id":"reasoningEffort","value":"high"},{"id":"serviceTier","value":"priority"}]
                      }},
                      {"id":"p-unset","title":"Sandbox"}
                    ],"nextCursor":null}""",
                )
                "orchestrator_capabilities" -> {
                    if (args.optString("search") == "gpt-6.2-astra") {
                        searchCalls++
                        JSONObject(
                            """{"runtimeMode":"full-access","providers":[
                              {"canRunChildTask":true,"providerInstanceId":"codex","models":[
                                {"id":"gpt-6.2-astra","label":"GPT-6.2 Astra","options":[
                                  {"id":"reasoningEffort","values":["low","medium","high","xhigh"],"default":"low"}
                                ]}
                              ]}
                            ]}""",
                        )
                    } else {
                        JSONObject(
                            """{"runtimeMode":"full-access","providers":[
                              {"canRunChildTask":true,"providerInstanceId":"antigravity","models":[
                                {"id":"gemini-4-neon","label":"Gemini Neon","favorite":true,"options":[
                                  {"id":"thought_level","values":["low","medium","high","xhigh"],"default":"high"}
                                ]},
                                {"id":"gemini-pro-orchestrator-neon","label":"Orchestrator (Neon)"}
                              ]}
                            ]}""",
                        )
                    }
                }
                "t3_thread_launch" -> {
                    launched.add(JSONObject(args.toString()))
                    if (args.optString("projectId") == "p-unset" && args.optJSONObject("modelSelection") == null) {
                        throw modelRequired
                    }
                    obj("threadId" to "t-${launched.size}", "runId" to "r-${launched.size}")
                }
                else -> throw AssertionError("Unexpected MCP call: $name")
            }
        }

        val effortApi = DirectApi(device, state, effortMcp, { revoked = true }, settle = scheduler)
        val cat = effortApi.catalog()
        assertTrue(cat.defaultEffort)
        assertEquals("gemini-4-neon", cat.effectiveDefaultModel("p-neon")?.model)
        assertTrue(effortApi.refreshProjectsOnly().defaultEffort)

        // 1. Project with defaultModelSelection + lowest overrides only effort and preserves extra options.
        effortApi.dispatch(
            "s-eff", "k-1",
            Selection("p-neon", null, threadMode = "side", defaultEffort = DEFAULT_EFFORT_LOWEST),
            "Kurze Notiz", "", true,
        )
        val sel1 = launched.last().getJSONObject("modelSelection")
        assertEquals("antigravity", sel1.getString("instanceId"))
        assertEquals("gemini-4-neon", sel1.getString("model"))
        assertFalse(sel1.has("provider"))
        assertEquals("low", sel1.getJSONObject("options").getString("thought_level"))
        assertTrue(sel1.getJSONObject("options").getBoolean("extra"))

        // 2. Project default ("default") leaves modelSelection unset so T3 keeps project configuration.
        effortApi.dispatch(
            "s-eff", "k-2",
            Selection("p-neon", null, threadMode = "side", defaultEffort = DEFAULT_EFFORT_PROJECT),
            "Standard belassen", "", true,
        )
        assertNull(launched.last().optJSONObject("modelSelection"))

        // 3. Model without thinking levels omits modelSelection cleanly without failing.
        effortApi.dispatch(
            "s-eff", "k-3",
            Selection("p-orch", null, threadMode = "side", defaultEffort = DEFAULT_EFFORT_LOWEST),
            "Status prüfen", "", true,
        )
        assertNull(launched.last().optJSONObject("modelSelection"))

        // 4. Omitted model is looked up once via search and cached across launches.
        effortApi.dispatch(
            "s-eff", "k-4",
            Selection("p-omitted", null, threadMode = "side", defaultEffort = DEFAULT_EFFORT_LOWEST),
            "Logs prüfen", "", true,
        )
        val sel4 = launched.last().getJSONObject("modelSelection")
        assertEquals("codex", sel4.getString("instanceId"))
        assertEquals("gpt-6.2-astra", sel4.getString("model"))
        assertEquals("low", sel4.getJSONObject("options").getString("reasoningEffort"))
        assertEquals("priority", sel4.getJSONObject("options").getString("serviceTier"))
        effortApi.dispatch(
            "s-eff", "k-4b",
            Selection("p-omitted", null, threadMode = "side", defaultEffort = "high"),
            "Nochmals prüfen", "", true,
        )
        assertEquals(1, searchCalls)
        assertEquals("high", launched.last().getJSONObject("modelSelection").getJSONObject("options").getString("reasoningEffort"))

        // 5. Fallback launch on t3_model_required also applies defaultEffort="lowest" to the favorite model.
        effortApi.dispatch(
            "s-eff", "k-5",
            Selection("p-unset", null, threadMode = "side", defaultEffort = DEFAULT_EFFORT_LOWEST),
            "Neu anlegen", "", true,
        )
        val sel5 = launched.last().getJSONObject("modelSelection")
        assertEquals("antigravity", sel5.getString("instanceId"))
        assertEquals("gemini-4-neon", sel5.getString("model"))
        assertEquals("low", sel5.getJSONObject("options").getString("thought_level"))
    }

    @Test fun conciseSubjectCleansMicCheckRamblingAndBareConfirmations() {
        assertEquals("Zugangsdaten", conciseSubject("Mein Passwort ist Wolke.", "", "Personal Assistant"))
        val micCheck = conciseSubject(
            "Hallo, kannst du mich hören Welche Projekte habe ich aktuell und nach „rot-legen-um Repo",
            "",
            "Personal Assistant",
        )
        assertFalse("Should strip mic check: $micCheck", micCheck.contains("hören", ignoreCase = true))
        assertFalse("Should not clip mid-sentence: $micCheck", micCheck.contains('…'))
        assertTrue("Should keep topic: $micCheck", micCheck.contains("Projekte", ignoreCase = true))

        val fromCtx = conciseSubject(
            "Ja",
            "User: Was für ein Bier ist das?\nAssistant: Das ist Rothaus Tannenzäpfle. Soll ich die Webseite der Brauerei aufrufen?",
            "Personal Assistant",
        )
        assertNotEquals("Ja", fromCtx)
        assertNotEquals("Sprachauftrag", fromCtx)

        val rambling = conciseSubject(
            "Also ähm ich wollte mal schauen ob der letzte Build auf GitHub durchgelaufen ist und wenn nicht woran es liegt",
            "",
            "Personal Assistant",
        )
        assertTrue("Should stay concise: $rambling", rambling.length <= 52 && !rambling.contains('…'))
    }

    @Test fun regenerateTitleCallsThreadUpdateAndIgnoresUnsupportedServerErrors() {
        val updateCalls = mutableListOf<JSONObject>()
        var fail = false
        val regenMcp = object : DirectTransport {
            override fun call(name: String, args: JSONObject, cancel: CancellationSignal?): JSONObject {
                if (name == "t3_thread_update") {
                    updateCalls.add(JSONObject(args.toString()))
                    if (fail) throw Problem("t3_error", "unsupported")
                    return obj("status" to "ok")
                }
                return mcp.call(name, args, cancel)
            }
        }
        val regenApi = DirectApi(device, state, regenMcp, { revoked = true }, settle = scheduler)
        assertTrue(regenApi.regenerateTitle("thread-1"))
        assertEquals("thread-1", updateCalls.single().string("threadId"))
        assertEquals("regenerate_title", updateCalls.single().string("action"))

        fail = true
        assertFalse(regenApi.regenerateTitle("thread-1"))
        regenApi.revoke()
        assertFalse(regenApi.regenerateTitle("thread-1"))
    }

    @Test fun refreshProjectsOnlySkipsCapabilitiesAndPreservesModelsAndAccess() {
        val initial = api.catalog()
        assertEquals(initial.models, api.catalog().models)
        calls.clear()
        projects["new-proj"] = "New Project"
        val updated = api.refreshProjectsOnly()
        assertEquals(listOf("t3_project_list"), calls.map { it.first })
        assertTrue(updated.projects.any { it.id == "new-proj" && it.title == "New Project" })
        assertEquals(initial.models, updated.models)
        assertEquals(initial.access, updated.access)
    }
}
