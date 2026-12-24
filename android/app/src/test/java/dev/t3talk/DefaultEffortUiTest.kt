package dev.t3talk

import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.t3talk.security.DeviceCredentials
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import org.json.JSONObject

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "de-rDE-w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class DefaultEffortUiTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private var screen: ActivityController<MainActivity>? = null

    @After fun cleanUp() {
        screen?.pause()?.stop()?.destroy()
        screen = null
        app.getSharedPreferences("talk", Context.MODE_PRIVATE).edit().clear().commit()
        Talk.agent = null
        Talk.defaultEffort = DEFAULT_EFFORT_LOWEST
    }

    private fun demoCatalog(defaultEffortSupported: Boolean = true): Catalog = Catalog(
        projects = listOf(
            Project("personal", "Personal Assistant", DefaultModel("antigravity", "gemini-4-neon", mapOf("thought_level" to "medium"))),
            Project("shop", "Webshop", DefaultModel("codex", "gpt-6.3-astra", mapOf("reasoningEffort" to "medium"))),
            Project("infra", "Infra", DefaultModel("antigravity", "gemini-pro-orchestrator-neon")),
        ),
        defaultProject = "personal",
        models = listOf(
            Agent("antigravity", "gemini-4-neon", "Gemini Neon", listOf("low", "medium", "high", "xhigh"), "high", effortId = "thought_level", favorite = true),
            Agent("codex", "gpt-6.3-astra", "GPT-6.3 Astra", listOf("low", "medium", "high", "xhigh"), "medium", effortId = "reasoningEffort"),
            Agent("antigravity", "gemini-pro-orchestrator-neon", "Orchestrator (Neon)"),
        ),
        mode = "api",
        voices = listOf("nuri"),
        access = "full-access",
        liveModels = listOf(LIVE_12),
        mainThreads = mapOf("personal" to "one"),
        liveVideo = true,
        defaultEffort = defaultEffortSupported,
    )

    private fun startWithCatalog(defaultEffortSupported: Boolean = true): MainActivity {
        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN),
        ).setup()
        screen = controller
        until { !Talk.loading }
        val api = DemoApi()
        withCatalog(api)
        Talk.catalog = demoCatalog(defaultEffortSupported)
        Talk.projectId = "personal"
        Talk.notifyUi()
        advance(50)
        return controller.get()
    }

    @Test fun settingsAndDefaultModelEffortPickerWorkAndRenderScreenshots() {
        val activity = startWithCatalog()
        val root = activity.content()

        // Default on fresh startup is lowest thinking level.
        assertNull(Talk.agent)
        assertEquals(DEFAULT_EFFORT_LOWEST, Talk.defaultEffort)
        assertEquals(DEFAULT_EFFORT_LOWEST, Talk.current.defaultEffort)

        // Open Settings and verify subtitle shows Standard · Niedrigste Stufe.
        root.press("Einstellungen")
        val settingsDialog = ShadowDialog.getLatestDialog()
        val settingsView = settingsDialog.content()
        assertTrue(settingsView.hasText("Modell für neue Threads"))
        assertTrue(settingsView.hasText("Standard · Niedrigste Stufe"))
        root.capture("settings-default-effort", settingsDialog)

        // Tap Modell für neue Threads -> shows Standard with current effort policy.
        settingsView.press("Modell für neue Threads")
        val modelDialog = ShadowDialog.getLatestDialog()
        val modelView = modelDialog.content()
        assertTrue(modelView.hasText("Standard"))
        assertTrue(modelView.hasText("Vorgabe von T3 · Niedrigste Stufe"))
        root.capture("model-picker-default-effort", modelDialog)

        // Tap Standard -> opens Denkstufe sheet for Standardmodell.
        modelView.press("Standard")
        val effortDialog = ShadowDialog.getLatestDialog()
        val effortView = effortDialog.content()
        assertTrue(effortView.hasText("Denkstufe"))
        assertTrue(effortView.hasText("Standardmodell"))
        assertTrue(effortView.hasText("Aktuelles Projekt: Gemini Neon (niedrigste: low)"))
        assertTrue(effortView.hasText("Niedrigste Stufe"))
        assertTrue(effortView.hasText("Projektvorgabe"))
        assertTrue(effortView.hasText("low"))
        assertTrue(effortView.hasText("medium"))
        assertTrue(effortView.hasText("high"))
        assertTrue(effortView.hasText("xhigh"))
        root.capture("default-effort-sheet", effortDialog)

        // Choose Projektvorgabe -> persists and updates Talk.current.
        effortView.press("Projektvorgabe")
        assertNull(Talk.agent)
        assertEquals(DEFAULT_EFFORT_PROJECT, Talk.defaultEffort)
        assertEquals(DEFAULT_EFFORT_PROJECT, Talk.current.defaultEffort)
        assertEquals(
            DEFAULT_EFFORT_PROJECT,
            app.getSharedPreferences("talk", Context.MODE_PRIVATE).getString("defaultEffort", null),
        )

        // Reopen Settings -> shows Standard · Projektvorgabe, then switch to fixed level "medium".
        root.press("Einstellungen")
        val settings2 = ShadowDialog.getLatestDialog().content()
        assertTrue(settings2.hasText("Standard · Projektvorgabe"))
        settings2.press("Modell für neue Threads")
        ShadowDialog.getLatestDialog().content().press("Standard")
        ShadowDialog.getLatestDialog().content().press("medium")
        assertNull(Talk.agent)
        assertEquals("medium", Talk.defaultEffort)
        assertEquals("medium", Talk.current.defaultEffort)

        // Pick an explicit model -> Talk.current.defaultEffort becomes null while Talk.defaultEffort stays remembered.
        root.press("Einstellungen")
        val settings3 = ShadowDialog.getLatestDialog().content()
        assertTrue(settings3.hasText("Standard · medium"))
        settings3.press("Modell für neue Threads")
        ShadowDialog.getLatestDialog().content().press("Gemini Neon")
        ShadowDialog.getLatestDialog().content().press("xhigh")
        assertEquals("gemini-4-neon", Talk.agent?.model)
        assertEquals("xhigh", Talk.agent?.effort)
        assertNull(Talk.current.defaultEffort)
        assertEquals("medium", Talk.defaultEffort)

        // Switch back to Standard -> Niedrigste Stufe.
        root.press("Einstellungen")
        ShadowDialog.getLatestDialog().content().press("Modell für neue Threads")
        ShadowDialog.getLatestDialog().content().press("Standard")
        ShadowDialog.getLatestDialog().content().press("Niedrigste Stufe")
        assertNull(Talk.agent)
        assertEquals(DEFAULT_EFFORT_LOWEST, Talk.defaultEffort)
        assertEquals(DEFAULT_EFFORT_LOWEST, Talk.current.defaultEffort)
    }

    @Test fun olderPairedServerShowsUpgradeHintInDefaultEffortSheet() {
        val activity = startWithCatalog(defaultEffortSupported = false)
        val root = activity.content()
        root.press("Einstellungen")
        ShadowDialog.getLatestDialog().content().press("Modell für neue Threads")
        ShadowDialog.getLatestDialog().content().press("Standard")
        val effortView = ShadowDialog.getLatestDialog().content()
        assertTrue(effortView.hasText("Für Denkstufen am Standardmodell bitte den Sprachdienst aktualisieren."))
    }

    @Test @Config(qualifiers = "en-rUS-w412dp-h892dp-xxhdpi")
    fun englishLocaleRendersDefaultEffortSheetCleanly() {
        val activity = startWithCatalog()
        val root = activity.content()
        root.press("Einstellungen")
        val settingsView = ShadowDialog.getLatestDialog().content()
        assertTrue(settingsView.hasText("Model for new threads"))
        assertTrue(settingsView.hasText("Default · Lowest level"))
        settingsView.press("Model for new threads")
        ShadowDialog.getLatestDialog().content().press("Default")
        val effortDialog = ShadowDialog.getLatestDialog()
        val effortView = effortDialog.content()
        assertTrue(effortView.hasText("Thinking effort"))
        assertTrue(effortView.hasText("Default model"))
        assertTrue(effortView.hasText("Current project: Gemini Neon (lowest: low)"))
        assertTrue(effortView.hasText("Lowest level"))
        assertTrue(effortView.hasText("Project default"))
        root.capture("default-effort-sheet-en", effortDialog)
    }

    @Test fun gatewayParsesDefaultEffortSupportAndSendsDefaultEffortOnlyForStandardModel() {
        val dispatchedPayloads = mutableListOf<JSONObject>()
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val worker = Thread {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { conn ->
                    val input = conn.getInputStream()
                    val reader = BufferedReader(InputStreamReader(input))
                    val requestLine = reader.readLine() ?: return@use
                    var contentLength = 0
                    while (true) {
                        val header = reader.readLine() ?: break
                        if (header.isEmpty()) break
                        if (header.lowercase().startsWith("content-length:")) {
                            contentLength = header.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                    val reqBody = if (contentLength > 0) {
                        CharArray(contentLength).also { buf ->
                            var read = 0
                            while (read < contentLength) {
                                val n = reader.read(buf, read, contentLength - read)
                                if (n <= 0) break
                                read += n
                            }
                        }.concatToString()
                    } else ""
                    val path = requestLine.split(" ").getOrNull(1).orEmpty()
                    val respBody = if (path.startsWith("/v1/bootstrap")) {
                        """{
                            "projects":[{"id":"p1","title":"Personal Assistant","defaultModel":{"provider":"antigravity","model":"gemini-4-neon","options":{"thought_level":"medium"}}}],
                            "defaultProjectId":"p1",
                            "models":[{"provider":"antigravity","model":"gemini-4-neon","label":"Gemini Neon","options":[{"id":"thought_level","values":["low","medium","high"],"default":"high"}]}],
                            "mode":"api","voices":["nuri"],"access":"full-access","liveModels":["gpt-live-1.2"],
                            "defaultEffort":true,
                            "defaultModel":{"provider":"codex","model":"gpt-6.3-astra"}
                        }"""
                    } else {
                        dispatchedPayloads.add(JSONObject(reqBody))
                        """{"threadId":"t1","runId":"r1","text":"Gestartet.","watching":true,"projectId":"p1"}"""
                    }
                    val bytes = respBody.toByteArray()
                    val out = conn.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                            .toByteArray(),
                    )
                    out.write(bytes)
                    out.flush()
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val url = "http://127.0.0.1:${server.localPort}"
            val gateway = Gateway(DeviceCredentials(url, "test-token", direct = false))
            val cat = gateway.catalog()
            assertTrue(cat.defaultEffort)
            assertEquals("gemini-4-neon", cat.projects.single().defaultModel?.model)
            assertEquals("gpt-6.3-astra", cat.serverModel?.model)
            assertEquals("gpt-6.3-astra", cat.effectiveDefaultModel("p1")?.model)

            // Standard model sends defaultEffort="lowest" and omits provider/model/effort.
            gateway.dispatch(
                "s1", "k1",
                Selection("p1", null, threadMode = "side", defaultEffort = DEFAULT_EFFORT_LOWEST),
                "Notiere Milch", "", true,
            )
            assertEquals("lowest", dispatchedPayloads[0].optString("defaultEffort"))
            assertFalse(dispatchedPayloads[0].has("model"))
            assertFalse(dispatchedPayloads[0].has("effort"))

            // Explicit model sends provider/model/effort and omits defaultEffort.
            gateway.dispatch(
                "s1", "k2",
                Selection("p1", cat.models.single().copy(effort = "high"), threadMode = "side", defaultEffort = DEFAULT_EFFORT_LOWEST),
                "Tiefe Analyse", "", true,
            )
            assertEquals("gemini-4-neon", dispatchedPayloads[1].optString("model"))
            assertEquals("high", dispatchedPayloads[1].optString("effort"))
            assertFalse(dispatchedPayloads[1].has("defaultEffort"))
        } finally {
            server.close()
            worker.join(1000)
        }
    }

    private fun MainActivity.content() = findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
    private fun Dialog.content() = findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
    private fun View.elements(): Sequence<View> = sequence {
        yield(this@elements)
        if (this@elements is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).elements())
    }
    private fun View.hasText(value: String) = elements().any { it is TextView && it.text.toString() == value }
    private fun View.press(value: String) {
        var v: View = elements().first { it.contentDescription == value || it is TextView && it.text.toString() == value }
        while (!v.isClickable) v = v.parent as View
        check(v.performClick())
        advance(40)
    }
    private fun View.capture(name: String, panel: Dialog? = null) {
        advance(40)
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
        measure(exact(w), exact(h))
        layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        draw(canvas)
        if (panel != null) {
            val child = panel.content()
            val maxHeight = (h * .85).toInt()
            child.measure(exact(w), View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
            child.layout(0, 0, w, child.measuredHeight)
            canvas.drawColor(0x94000000.toInt())
            canvas.translate(0f, (h - child.height).toFloat())
            child.draw(canvas)
        }
        val dir = File("build/screens").also { it.mkdirs() }
        File(dir, "$name.png").outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bmp.recycle()
    }
}
