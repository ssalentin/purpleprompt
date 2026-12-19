package dev.t3talk.direct

import dev.t3talk.Agent
import dev.t3talk.Catalog
import dev.t3talk.Project
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectMetadataTest {
    private val catalog = Catalog(
        projects = listOf(
            Project("no-proj", "No project"),
            Project("personal", "Personal Assistant"),
            Project("shop", "Webshop"),
            Project("talk", "purpleprompt"),
        ),
        defaultProject = "personal",
        models = listOf(
            Agent("openai", "gpt-5.4", "GPT-5.4"),
            Agent("test", "swift", "Swift"),
        ),
        mode = "chatgpt",
        voices = listOf("marin"),
        access = "full-access",
    )

    private fun threadJson(
        id: String,
        title: String? = "Auftrag $id",
        model: String? = "Testmodell",
        status: String = "running",
        parentThreadId: String? = null,
        relationshipToParent: String? = null,
        pendingRequestCount: Int = 0,
        blockedOnThreadWait: Boolean = false,
        explicitNulls: Boolean = false,
    ): JSONObject = JSONObject().apply {
        put("threadId", id)
        if (title != null) put("title", title) else if (explicitNulls) put("title", JSONObject.NULL)
        if (model != null) put("model", model) else if (explicitNulls) put("model", JSONObject.NULL)
        put("status", status)
        if (parentThreadId != null) put("parentThreadId", parentThreadId)
        else if (explicitNulls) put("parentThreadId", JSONObject.NULL)
        if (relationshipToParent != null) put("relationshipToParent", relationshipToParent)
        else if (explicitNulls) put("relationshipToParent", JSONObject.NULL)
        if (pendingRequestCount > 0) put("pendingRequestCount", pendingRequestCount)
        if (blockedOnThreadWait) put("blockedOnThreadWait", true)
    }

    private fun pageJson(
        threads: List<JSONObject>,
        total: Int = threads.size,
        nextCursor: Int? = null,
    ): JSONObject = JSONObject().apply {
        put("threads", JSONArray().apply { threads.forEach(::put) })
        put("total", total)
        put("nextCursor", nextCursor ?: JSONObject.NULL)
    }

    private fun JSONObject.stringList(key: String): List<String>? {
        val arr = optJSONArray(key) ?: return null
        return List(arr.length()) { arr.getString(it) }
    }

    @Test fun answersGermanAndEnglishAsrLiveQueriesWithPaginationAndDeduplication() {
        val calls = mutableListOf<JSONObject>()
        val metadata = DirectMetadata { args ->
            calls.add(args)
            if (args.optInt("cursor", 0) == 0) {
                pageJson(
                    threads = listOf(
                        threadJson("a", status = "running"),
                        threadJson("b", status = "waiting"),
                    ),
                    total = 4,
                    nextCursor = 2,
                )
            } else {
                pageJson(
                    threads = listOf(
                        threadJson("b", status = "waiting"),
                        threadJson("c", status = "running", parentThreadId = "a", relationshipToParent = "subagent"),
                        threadJson("d", status = "starting"),
                    ),
                    total = 4,
                    nextCursor = null,
                )
            }
        }

        val queries = listOf(
            "Wie viele Threads laufen jetzt gerade in T3?",
            "Wie viele Triads laufen jetzt gerade in T3-Code?",
            "Wie viele Triathlons laufen jetzt gerade in T3-Code?",
            "Wie viele Triathslaufen jetzt grade in T3-Code?",
            "Ja, wie viele Threadslaufen gerade in T3?",
            "Sag mir mal, wie viele Threads sind gerade aktiv in T 3 Code?",
            "Guck mal bitte nach, wie viele Threads aktuell in T3 laufen.",
            "Wie viele T3 Threads laufen noch?",
            "Wie viele Threads laufen in Tier drei?",
            "Wie viele Threads laufen in Tee drei?",
            "Schaue bitte kurz in den iCode nach, wie viele von meinen Threads sind im Moment aktiv",
            "Wie viele Aufträge laufen gerade?",
            "Wie viele Auftra\u0308ge laufen gerade?",
            "How many threads are running in T3?",
            "Tell me how many threads are running in T3?",
            "Ähm, ach so, genau, wie viele Threads laufen gerade in T3?",
            "Und bitte, wie viele Threads laufen gerade?",
        )

        for (q in queries) {
            calls.clear()
            val reply = metadata.answer("call-1", q, catalog, currentProject = "personal")
            assertEquals("Query failed: $q", "In T3 laufen 2 Hauptthreads. 1 wartet. Separat ist 1 Unteragent aktiv.", reply)
            assertEquals("Expected 2 paginated calls for: $q", 2, calls.size)
            assertEquals(true, calls[0].getBoolean("allProjects"))
            assertFalse(calls[0].has("projectId"))
            assertEquals(true, calls[0].getBoolean("includeSubagents"))
            assertEquals(0, calls[0].getInt("cursor"))
            assertEquals(2, calls[1].getInt("cursor"))
            assertEquals(100, calls[0].getInt("limit"))
            assertEquals(listOf("preparing", "queued", "starting", "running", "waiting"), calls[0].stringList("statuses"))
        }
    }

    @Test fun distinguishesListVsCountAndStatusFiltersAndNonLivePagination() {
        val calls = mutableListOf<JSONObject>()
        val metadata = DirectMetadata { args ->
            calls.add(args)
            val statuses = args.stringList("statuses")
            when {
                statuses == listOf("completed") -> pageJson(
                    threads = listOf(threadJson("j", title = "Release", model = "GPT-5.4", status = "completed")),
                    total = 182,
                    nextCursor = 100,
                )
                statuses == listOf("failed") -> pageJson(
                    threads = listOf(threadJson("f1", title = "Broken CI", model = null, status = "failed", explicitNulls = true)),
                    total = 1,
                )
                args.has("settled") && !args.getBoolean("settled") -> pageJson(
                    threads = listOf(
                        threadJson("o1", title = "Offen 1", status = "idle"),
                        threadJson("o2", title = "Offen 2", status = "idle"),
                    ),
                    total = 2,
                )
                args.has("settled") && args.getBoolean("settled") -> pageJson(
                    threads = listOf(threadJson("s1", title = "Alt", status = "completed")),
                    total = 7,
                )
                statuses != null -> pageJson(
                    threads = listOf(
                        threadJson("a", title = "Auftrag a", status = "running"),
                        threadJson("b", title = "Auftrag b", status = "queued"),
                        threadJson("c", title = "Auftrag c", status = "running", parentThreadId = "a", relationshipToParent = "subagent"),
                        threadJson("d", title = "Auftrag d", status = "preparing"),
                    ),
                    total = 4,
                )
                else -> pageJson(
                    threads = listOf(
                        threadJson("x1", title = "Eins", status = "idle"),
                        threadJson("x2", title = "Zwei", status = "idle"),
                    ),
                    total = 2,
                )
            }
        }

        val listRunning = metadata.answer("s", "Liste alle laufenden Threads auf", catalog, "personal")
        assertEquals(
            "In T3 laufen 2 Hauptthreads. 1 wartet. Separat ist 1 Unteragent aktiv. Auftrag a mit Testmodell. Auftrag d mit Testmodell.",
            listRunning,
        )

        val whatRunningDe = metadata.answer("s", "Was läuft gerade in T3?", catalog, "personal")
        assertTrue(whatRunningDe!!.contains("Auftrag a mit Testmodell"))

        val whatRunningEn = metadata.answer("s", "What's running in T3?", catalog, "personal")
        assertTrue(whatRunningEn!!.contains("Auftrag a mit Testmodell"))

        val terse = metadata.answer("s", "Aktive Threads", catalog, "personal")
        assertTrue(terse!!.contains("Auftrag a mit Testmodell"))

        calls.clear()
        val doneCount = metadata.answer("s", "Wie viele Threads sind in T3 abgeschlossen?", catalog, "personal")
        assertEquals("In T3 sind 182 Hauptthreads abgeschlossen.", doneCount)
        assertEquals(1, calls.size)
        assertEquals(false, calls[0].getBoolean("includeSubagents"))

        calls.clear()
        val failedList = metadata.answer("s", "Welche Threads sind fehlgeschlagen?", catalog, "personal")
        assertEquals("In T3 ist 1 Hauptthread fehlgeschlagen. Broken CI.", failedList)
        assertEquals(listOf("failed"), calls[0].stringList("statuses"))

        calls.clear()
        val openCount = metadata.answer("s", "Wie viele Threads sind offen?", catalog, "personal")
        assertEquals("In T3 sind 2 Hauptthreads offen.", openCount)
        assertEquals(false, calls[0].getBoolean("settled"))

        calls.clear()
        val settledCount = metadata.answer("s", "Wie viele Threads sind in T3 abgelegt?", catalog, "personal")
        assertEquals("In T3 sind 7 Hauptthreads abgelegt.", settledCount)
        assertEquals(true, calls[0].getBoolean("settled"))

        calls.clear()
        val allList = metadata.answer("s", "Welche Threads gibt es in T3?", catalog, "personal")
        assertEquals("In T3 sind 2 Hauptthreads vorhanden. Eins mit Testmodell. Zwei mit Testmodell.", allList)
        assertFalse(calls[0].has("statuses"))
        assertFalse(calls[0].has("settled"))

        val waitingList = metadata.answer("s", "Welche Threads warten gerade in T3?", catalog, "personal")
        assertEquals("In T3 wartet 1 Hauptthread auf Eingabe oder Ausführung. Auftrag b mit Testmodell.", waitingList)

        val queueCount = metadata.answer("s", "Wie viele Threads sind noch in der Warteschlange?", catalog, "personal")
        assertEquals("In T3 wartet 1 Hauptthread auf Eingabe oder Ausführung.", queueCount)

        val approvalList = metadata.answer("s", "Welche Threads warten auf eine Freigabe?", catalog, "personal")
        assertEquals("In T3 wartet 1 Hauptthread auf Eingabe oder Ausführung. Auftrag b mit Testmodell.", approvalList)

        val combined = metadata.answer("s", "Welche Threads laufen oder warten gerade in T3?", catalog, "personal")
        assertTrue(combined!!.startsWith("In T3 laufen 2 Hauptthreads. 1 wartet."))
    }

    @Test fun separatesForksLegacySubagentsWaitingSignalsAndTruncatesLists() {
        val calls = mutableListOf<JSONObject>()
        val metadata = DirectMetadata { args ->
            calls.add(args)
            if (args.optInt("cursor", 0) == 0) {
                pageJson(
                    threads = listOf(
                        threadJson("main-run", title = "A".repeat(120), model = null, status = "running", explicitNulls = true),
                        threadJson("fork-run", title = "Forked", model = "GPT-5.4", status = "running", parentThreadId = "main-run", relationshipToParent = "fork"),
                        threadJson("pending-req", title = "Needs input", status = "running", pendingRequestCount = 1),
                        threadJson("blocked-wait", title = "Blocked", status = "running", blockedOnThreadWait = true),
                        threadJson("sub-legacy", title = "Legacy Sub", status = "running", parentThreadId = "main-run", relationshipToParent = null, explicitNulls = true),
                        threadJson("sub-wait", title = "Waiting Sub", status = "waiting", parentThreadId = "main-run", relationshipToParent = "subagent"),
                    ),
                    total = 10,
                    nextCursor = 6,
                )
            } else {
                pageJson(
                    threads = listOf(
                        threadJson("run-3", title = "Run 3", status = "running"),
                        threadJson("run-4", title = "Run 4", status = "running"),
                        threadJson("run-5", title = "Run 5", status = "running"),
                        threadJson("run-6", title = "", model = null, status = "running", explicitNulls = true),
                        threadJson("sub-active-2", title = "Sub 2", status = "running", relationshipToParent = "subagent"),
                    ),
                    total = 10,
                    nextCursor = null,
                )
            }
        }

        val liveList = metadata.answer("s", "Welche Threads laufen in T3?", catalog, null)!!
        assertTrue(
            liveList.startsWith(
                "In T3 laufen 6 Hauptthreads. 2 warten. Separat sind 2 Unteragenten aktiv. 1 Unteragent wartet. "
            )
        )
        assertTrue(liveList.contains("A".repeat(95) + ". Forked mit GPT-5.4."))
        assertFalse(liveList.contains("A".repeat(96)))
        assertFalse(liveList.contains("mit null"))
        assertTrue(liveList.endsWith(". Und weitere."))

        calls.clear()
        val subActive = metadata.answer("s", "Wie viele Unteragenten arbeiten gerade in T3?", catalog, null)
        assertEquals("In T3 laufen 2 Unteragenten. 1 wartet.", subActive)
        assertEquals(2, calls.size)

        calls.clear()
        val subAll = metadata.answer("s", "Wie viele Unteragenten gibt es in T3?", catalog, null)
        assertEquals("In T3 sind 3 Unteragenten vorhanden.", subAll)
        assertEquals(2, calls.size)
        assertEquals(true, calls[0].getBoolean("includeSubagents"))
    }

    @Test fun scopesNamedProjectsAndCurrentProjectDeicticsWhileKeepingAllProjectsDefault() {
        val calls = mutableListOf<JSONObject>()
        val metadata = DirectMetadata { args ->
            calls.add(args)
            val rows = when (args.optString("projectId", "")) {
                "shop" -> listOf(threadJson("s1", title = "Checkout", status = "running"))
                "talk" -> listOf(threadJson("t1", title = "Direct MCP", status = "running"))
                "personal" -> listOf(threadJson("p1", title = "Kalender", status = "running"))
                else -> listOf(
                    threadJson("s1", title = "Checkout", status = "running"),
                    threadJson("p1", title = "Kalender", status = "running"),
                )
            }
            pageJson(rows)
        }

        // Default is allProjects even with currentProject selected.
        val allReply = metadata.answer("s", "Wie viele Threads laufen gerade?", catalog, currentProject = "personal")
        assertEquals("In T3 laufen 2 Hauptthreads.", allReply)
        assertEquals(true, calls.last().getBoolean("allProjects"))
        assertFalse(calls.last().has("projectId"))

        // Named project overrides currentProject.
        val shopReply = metadata.answer("s", "Wie viele Threads laufen im Projekt Webshop?", catalog, currentProject = "personal")
        assertEquals("In Webshop läuft 1 Hauptthread.", shopReply)
        assertEquals("shop", calls.last().getString("projectId"))
        assertEquals(false, calls.last().getBoolean("allProjects"))

        // Split spoken words match compact project names.
        val splitShop = metadata.answer("s", "Wie viele Threads laufen im Web Shop?", catalog, currentProject = "personal")
        assertEquals("In Webshop läuft 1 Hauptthread.", splitShop)
        assertEquals("shop", calls.last().getString("projectId"))

        val splitTalk = metadata.answer("s", "Wie viele Threads laufen in Purple Prompt?", catalog, currentProject = "personal")
        assertEquals("In purpleprompt läuft 1 Hauptthread.", splitTalk)
        assertEquals("talk", calls.last().getString("projectId"))

        // Explicit current-project reference uses currentProject when valid.
        val thisProject = metadata.answer("s", "Wie viele Threads laufen in diesem Projekt?", catalog, currentProject = "personal")
        assertEquals("In Personal Assistant läuft 1 Hauptthread.", thisProject)
        assertEquals("personal", calls.last().getString("projectId"))
        assertEquals(false, calls.last().getBoolean("allProjects"))

        val currentProjectEn = metadata.answer("s", "How many threads are running in this project?", catalog, currentProject = "shop")
        assertEquals("In Webshop läuft 1 Hauptthread.", currentProjectEn)
        assertEquals("shop", calls.last().getString("projectId"))

        // Explicit current-project reference returns null if no concrete currentProject is active.
        val callCountBefore = calls.size
        assertNull(metadata.answer("s", "Wie viele Threads laufen in diesem Projekt?", catalog, currentProject = null))
        assertNull(metadata.answer("s", "Wie viele Threads laufen in diesem Projekt?", catalog, currentProject = "auto"))
        assertNull(metadata.answer("s", "Wie viele Threads laufen in diesem Projekt?", catalog, currentProject = "no-proj"))
        assertNull(metadata.answer("s", "Welche Aufgaben sind in diesem Projekt noch offen?", catalog, currentProject = "personal"))
        // Substring trap must not match Webshop.
        assertNull(metadata.answer("s", "Wie viele Threads laufen im Verkaufswebshop?", catalog, currentProject = "personal"))
        // Ambiguous project words must return null.
        val ambiguousCatalog = catalog.copy(
            projects = listOf(Project("a1", "Alpha Core"), Project("a2", "Alpha Web")),
        )
        assertNull(metadata.answer("s", "Wie viele Threads laufen in Alpha?", ambiguousCatalog, currentProject = null))
        assertEquals(callCountBefore, calls.size)
    }

    @Test fun answersProjectAndModelListsWithoutCallingListPage() {
        var listCalls = 0
        val metadata = DirectMetadata {
            listCalls++
            pageJson(emptyList())
        }

        val projectsList = metadata.answer("s", "Welche Projekte gibt es in T3?", catalog, "personal")
        assertEquals("In T3 sind 4 Projekte verfügbar. No project, Personal Assistant, Webshop, purpleprompt", projectsList)

        val projectsStandalone = metadata.answer("s", "Welche Projekte gibt es?", catalog, "personal")
        assertEquals(projectsList, projectsStandalone)

        val projectsCount = metadata.answer("s", "Wie viele Projekte habe ich in T3?", catalog, "personal")
        assertEquals("In T3 sind 4 Projekte verfügbar.", projectsCount)

        for (q in listOf(
            "Welche Projekte gibt es denn?",
            "Welche Projekte stehen zur Auswahl?",
            "Hast du eine Projektliste?",
            "Bekommst du eine Projektliste?",
            "Was für Projekte habe ich?",
            "Welche Projekte liefert der MCP?",
            "Zeig mir die Projektliste",
            "Welche Projekte kannst du sehen?",
            "What projects do I have?",
        )) {
            assertEquals("Query failed: $q", projectsList, metadata.answer("s", q, catalog, "personal"))
        }

        val modelsList = metadata.answer("s", "Welche Modelle sind in T3 verfügbar?", catalog, "personal")
        assertEquals("In T3 sind 2 Modelle verfügbar. GPT-5.4, Swift", modelsList)

        val modelsAvail = metadata.answer("s", "Welche Modelle stehen zur Verfügung?", catalog, "personal")
        assertEquals(modelsList, modelsAvail)

        val modelsCount = metadata.answer("s", "Wie viele Modelle gibt es in T3?", catalog, "personal")
        assertEquals("In T3 sind 2 Modelle verfügbar.", modelsCount)

        val singleCatalog = catalog.copy(
            projects = listOf(Project("p1", "Webshop")),
            models = listOf(Agent("test", "swift", "Swift")),
        )
        assertEquals("In T3 ist 1 Projekt verfügbar. Webshop", metadata.answer("s", "Welche Projekte gibt es?", singleCatalog, null))
        assertEquals("In T3 ist 1 Modell verfügbar. Swift", metadata.answer("s", "Welche Modelle sind in T3 verfügbar?", singleCatalog, null))

        val emptyCatalog = catalog.copy(projects = emptyList(), models = emptyList())
        assertEquals("In T3 sind 0 Projekte verfügbar.", metadata.answer("s", "Welche Projekte gibt es in T3?", emptyCatalog, null))
        assertEquals("In T3 sind 0 Modelle verfügbar.", metadata.answer("s", "Welche Modelle sind in T3 verfügbar?", emptyCatalog, null))

        // Long project list is capped at 1250 characters after the header.
        val manyProjects = (1..200).map { Project("p$it", "Projekt-Nummer-$it") }
        val longReply = metadata.answer("s", "Welche Projekte gibt es in T3?", catalog.copy(projects = manyProjects), null)!!
        assertTrue(longReply.startsWith("In T3 sind 200 Projekte verfügbar. "))
        assertEquals(1250, longReply.substringAfter("verfügbar. ").length)

        assertEquals(0, listCalls)
    }

    @Test fun handlesZeroCountsWaitingOnlySubagentsBlankTitlesAndMalformedPages() {
        var mode = "empty"
        val metadata = DirectMetadata { _ ->
            when (mode) {
                "empty" -> JSONObject()
                "waitingSubs" -> pageJson(
                    threads = listOf(
                        threadJson("sub-1", title = null, model = null, status = "waiting", parentThreadId = "p", relationshipToParent = "subagent", explicitNulls = true),
                        threadJson("sub-2", title = "   ", model = "", status = "queued", parentThreadId = "p", relationshipToParent = "subagent"),
                    ),
                    total = 2,
                )
                "blankTitle" -> JSONObject().put(
                    "threads",
                    JSONArray()
                        .put("not-an-object")
                        .put(JSONObject().put("status", "running")) // missing threadId skipped
                        .put(threadJson("t1", title = null, model = null, status = "running", explicitNulls = true)),
                )
                else -> error("boom")
            }
        }

        assertEquals("In T3 laufen 0 Hauptthreads.", metadata.answer("z", "Wie viele Threads laufen in T3?", catalog, null))
        assertEquals("In T3 warten 0 Hauptthreads auf Eingabe oder Ausführung.", metadata.answer("z", "Wie viele Threads warten in T3?", catalog, null))

        mode = "waitingSubs"
        assertEquals(
            "In T3 laufen 0 Hauptthreads. Separat sind 0 Unteragenten aktiv. 2 Unteragenten warten.",
            metadata.answer("z", "Wie viele Threads laufen in T3?", catalog, null),
        )
        assertEquals(
            "In T3 warten 2 Unteragenten auf Eingabe oder Ausführung. Thread. Thread.",
            metadata.answer("z", "Welche Unteragenten warten in T3?", catalog, null),
        )

        mode = "blankTitle"
        assertEquals(
            "In T3 läuft 1 Hauptthread. Thread.",
            metadata.answer("z", "Welche Threads laufen in T3?", catalog, null),
        )

        // Failed listPage must not leave stale session follow-up state armed.
        mode = "boom"
        var threw = false
        try {
            metadata.answer("z", "Wie viele Threads laufen in T3?", catalog, null)
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        mode = "empty"
        assertNull(metadata.answer("z", "Und bitte, wie viele aktive?", catalog, null))
    }

    @Test fun scopesFollowUpsToSessionChainsThemAndClearsOnNewTopicOrClear() {
        val calls = mutableListOf<JSONObject>()
        val metadata = DirectMetadata { args ->
            calls.add(args)
            val projectId = args.optString("projectId", "")
            val allRows = listOf(
                threadJson("c1", title = "Checkout", model = "gpt-5.4", status = "running") to "shop",
                threadJson("c2", title = "Reise", model = "gpt-5.4", status = "waiting") to "personal",
                threadJson("c3", title = "Worker", model = "gpt-5.4", status = "running", parentThreadId = "c1", relationshipToParent = "subagent") to "shop",
            )
            val statuses = args.stringList("statuses")
            val includeSubs = args.optBoolean("includeSubagents", true)
            val rows = allRows.filter { (row, pid) ->
                (projectId.isEmpty() || pid == projectId) &&
                    (statuses == null || row.getString("status") in statuses) &&
                    (includeSubs || !row.has("parentThreadId"))
            }.map { it.first }
            pageJson(rows)
        }

        // Unarmed follow-up returns null.
        assertNull(metadata.answer("call-1", "Und bitte, wie viele aktive?", catalog, "personal"))
        assertEquals(0, calls.size)

        // Arm with project-scoped threads query.
        val first = metadata.answer("call-1", "Wie viele Threads sind im Webshop offen?", catalog, "personal")
        assertEquals("In Webshop ist 1 Hauptthread offen.", first)
        assertEquals("shop", calls.last().getString("projectId"))

        // Filler follow-ups keep Webshop scope and chain.
        for (follow in listOf("Ja, wie viele aktive?", "Und bitte, wie viele aktive?", "Und dann, wie viele aktive?", "How many are running?")) {
            val reply = metadata.answer("call-1", follow, catalog, "personal")
            assertEquals("Follow-up failed: $follow", "In Webshop läuft 1 Hauptthread. Separat ist 1 Unteragent aktiv.", reply)
            assertEquals("shop", calls.last().getString("projectId"))
        }

        // 'welche' / 'which' lists thread names while preserving scope.
        val listed = metadata.answer("call-1", "Und welche laufen gerade?", catalog, "personal")
        assertEquals("In Webshop läuft 1 Hauptthread. Separat ist 1 Unteragent aktiv. Checkout mit gpt-5.4.", listed)
        assertEquals("shop", calls.last().getString("projectId"))

        // Additional status follow-ups in German & English keep scope and pass proper filters.
        assertEquals("In Webshop warten 0 Hauptthreads auf Eingabe oder Ausführung.", metadata.answer("call-1", "Which are waiting?", catalog, "personal"))
        assertEquals("shop", calls.last().getString("projectId"))
        assertEquals("In Webshop sind 0 Hauptthreads fehlgeschlagen.", metadata.answer("call-1", "How many failed?", catalog, "personal"))
        assertEquals(listOf("failed"), calls.last().stringList("statuses"))
        assertEquals("In Webshop sind 0 Hauptthreads abgeschlossen.", metadata.answer("call-1", "Und wie viele sind abgeschlossen?", catalog, "personal"))
        assertEquals(listOf("completed"), calls.last().stringList("statuses"))
        assertEquals("In Webshop ist 1 Hauptthread abgelegt.", metadata.answer("call-1", "Und wie viele sind abgelegt?", catalog, "personal"))
        assertEquals(true, calls.last().getBoolean("settled"))

        // Different session does NOT inherit call-1 state, and does NOT disturb call-1.
        assertNull(metadata.answer("call-2", "Und bitte, wie viele aktive?", catalog, "personal"))
        val stillArmed = metadata.answer("call-1", "Und bitte, wie viele aktive?", catalog, "personal")
        assertNotNull(stillArmed)

        // Subagent scope is preserved across follow-ups.
        assertEquals("In T3 ist 1 Unteragent vorhanden.", metadata.answer("call-sub", "Wie viele Unteragenten gibt es in T3?", catalog, "personal"))
        assertEquals("In T3 läuft 1 Unteragent.", metadata.answer("call-sub", "Ja, wie viele aktive?", catalog, "personal"))

        // Non-metadata turn clears session follow-up state.
        assertNull(metadata.answer("call-1", "Gut, was habe ich morgen für Termine?", catalog, "personal"))
        assertNull(metadata.answer("call-1", "Und bitte, wie viele aktive?", catalog, "personal"))

        // Explicit clear() clears session follow-up state.
        assertNotNull(metadata.answer("call-sub", "Wie viele Unteragenten gibt es in T3?", catalog, "personal"))
        metadata.clear("call-sub")
        assertNull(metadata.answer("call-sub", "Ja, wie viele aktive?", catalog, "personal"))

        // Projects or models query does NOT arm follow-ups and clears prior threads scope.
        assertNotNull(metadata.answer("call-proj", "Wie viele Threads laufen im Webshop?", catalog, "personal"))
        assertNotNull(metadata.answer("call-proj", "Welche Projekte gibt es in T3?", catalog, "personal"))
        assertNull(metadata.answer("call-proj", "Ja, wie viele aktive?", catalog, "personal"))

        // Follow-up with extra action is rejected and clears session.
        assertNotNull(metadata.answer("call-extra", "Wie viele Threads laufen im Webshop?", catalog, "personal"))
        assertNull(metadata.answer("call-extra", "Und bitte, wie viele aktive und starte den Build?", catalog, "personal"))
        assertNull(metadata.answer("call-extra", "Ja, wie viele aktive?", catalog, "personal"))
    }

    @Test fun strictlyRejectsCommandsExtraActionsAndNonT3Questions() {
        var listCalls = 0
        val metadata = DirectMetadata {
            listCalls++
            pageJson(emptyList())
        }

        val rejected = listOf(
            "",
            "   ",
            "Wie viele Threads hat der Prozessor?",
            "Wie viele Threads laufen im Python-Prozess?",
            "Wie viele Threads laufen in T3 und schreibe sie in die Readme.",
            "Wie viele Threads laufen in T3? Starte danach einen Build.",
            "Erstelle drei neue Threads.",
            "Welche Projekte sind bei iCode angelegt?",
            "Wie viele Tage laufen noch bis zum Festival?",
            "Wie viele Triads laufen gerade in T3 und schreibe sie in die Readme.",
            "Welche Projekte nutzen React?",
            "Was läuft gerade im Kino?",
            "Wie viele Aufträge sind heute bei unserem Shop eingegangen?",
            "Wie viele Threads laufen in diesem Gespräch?",
            "Wie viele Threads laufen bei GitHub?",
            "Wie viele Threads sind im Moment bei GitHub aktiv?",
            "Wie viele Threads laufen in T3 und bitte schick mir das Ergebnis.",
            "Stoppe alle laufenden Threads in T3.",
            "How many threads are running in T3 and delete the old ones?",
            "How many threads are running in T3? Fix the failing test.",
            "What version is running in T3?",
            "Welche Modelle sind besser?",
            "Was kosten die Modelle in T3?",
            "Welche Threads?",
            "Wie viele Triads gibt es in der Musik?",
            "Wie viele Triathlons laufen gerade in Deutschland?",
            "Welche Triathlons laufen in T3 am Sonntag?",
            "Wie viele Triathslaufen jetzt grade in T3 und schreibe sie in die Readme.",
            "Wie viele Triathslaufen gerade in München?",
            "Wie viele Threads laufen in T3? " + "a".repeat(360),
        )

        for (q in rejected) {
            assertNull("Expected null for: $q", metadata.answer("strict", q, catalog, "personal"))
        }
        assertEquals(0, listCalls)
    }

    @Test fun stopsPaginationIfNextCursorDoesNotAdvance() {
        var calls = 0
        val metadata = DirectMetadata { args ->
            calls++
            val cursor = args.optInt("cursor", 0)
            pageJson(
                threads = listOf(threadJson("t1", status = "running")),
                total = 1,
                nextCursor = cursor,
            )
        }

        val reply = metadata.answer("loop", "Wie viele Threads laufen in T3?", catalog, null)
        assertEquals("In T3 läuft 1 Hauptthread.", reply)
        assertEquals(1, calls)
    }
}
