package dev.t3talk

import android.app.Application
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.t3talk.costs.CostPolicy
import dev.t3talk.costs.CostRecord
import dev.t3talk.costs.LimitAction
import dev.t3talk.costs.showCostPanel
import dev.t3talk.live.OpenAiLiveClient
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "de-rDE-w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ByokUiTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private var screen: ActivityController<MainActivity>? = null

    private fun start(): MainActivity {
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN)).setup()
        screen = controller
        until { !Talk.loading }
        advance(50)
        return controller.get()
    }

    private fun seedDemoCosts() {
        val now = System.currentTimeMillis()
        Talk.costs.clearHistory()
        Talk.costs.updatePolicy(
            CostPolicy(
                dailyLimitUsd = 2.0,
                monthlyLimitUsd = 20.0,
                limitAction = LimitAction.CONFIRM,
                standbyIdleSec = 0,
                autoHangupIdleMin = 10,
                cameraReminderMin = 5,
                currentKeyOnly = true,
            ),
        )
        Talk.costs.recordCall(
            CostRecord("demo-1", now - 25 * 60_000L, 180, 180, 0, 60, 0.17, LIVE_12, "", confirmed = true, instantConnect = true),
        )
        Talk.costs.recordCall(
            CostRecord("demo-2", now - 3 * 3600_000L, 420, 390, 30, 0, 0.335, LIVE_12, "", confirmed = true, instantConnect = false),
        )
        Talk.costs.recordCall(
            CostRecord("demo-3", now - 2 * 86_400_000L, 900, 900, 0, 120, 0.79, LIVE_12, "", confirmed = true, instantConnect = true),
        )
    }

    private fun configureDemoApiCatalog() {
        val demoApi = DemoApi(subscription = false)
        Talk.api = demoApi
        Talk.catalog = demoApi.catalog().copy(
            mode = "api",
            voices = OpenAiLiveClient.voiceIds,
            liveModels = OpenAiLiveClient.liveModels,
            liveVideo = true,
            frameCheck = false,
            mainThreads = emptyMap(),
        )
        Talk.projectId = Talk.catalog!!.defaultProject
        Talk.chooseVoice("nuri")
        Talk.voiceName = "Nuri"
        Talk.notifyUi()
        advance(50)
    }

    @After fun reset() {
        Talk.call?.close()
        Talk.call = null
        Talk.previous = null
        Talk.costs.clearHistory()
        Talk.voiceName = null
        screen?.pause()?.stop()?.destroy()
        Talk.api = null
        Talk.catalog = null
        Talk.jobs = emptyList()
        Talk.activeCount = 0
        Talk.target = null
        Talk.error = null
    }

    @Test fun onboardingHighlightsDirectT3AndOpenAiApiSetup() {
        val activity = start()
        val root = activity.content()
        root.press("Purple Prompt einrichten")
        val panel = ShadowDialog.getLatestDialog()
        val view = panel.content()
        assertTrue(view.hasText("Direkt mit T3 + OpenAI API  ·  Empfohlen"))
        assertTrue(view.hasText("1. T3 MCP-Adresse einfügen"))
        assertTrue(view.hasText("2. OpenAI API-Schlüssel hinterlegen"))
        assertTrue(view.hasText("Sprachdienst (optional · Testphase)"))
        root.capture("setup-api", panel)
    }

    @Test fun homeCostBarAndCostPanelRenderCleanlyWithSafeDemoData() {
        val activity = start()
        seedDemoCosts()
        configureDemoApiCatalog()
        val root = activity.content()
        val costBar = root.elements().firstOrNull { it.contentDescription == "Kosten und Budgetkontrolle öffnen" }
        assertNotNull(costBar)
        assertEquals(View.VISIBLE, costBar!!.visibility)
        root.capture("home-costs")

        activity.showCostPanel()
        val panel = ShadowDialog.getLatestDialog()
        val view = panel.content()
        assertTrue(view.hasText("Kosten & Kontrolle"))
        assertTrue(view.hasText("Heute"))
        assertTrue(view.hasText("7 Tage"))
        assertTrue(view.hasText("Monat"))
        assertTrue(view.hasText("Tagesbudget"))
        assertTrue(view.hasText("Monatsbudget"))
        assertTrue(view.hasText("Intelligente Kontrolle"))
        assertTrue(view.hasText("Letzte Gespräche"))
        root.capture("cost-panel", panel)
        val dayBudgetLabel = view.elements().filterIsInstance<TextView>().first { it.text.toString() == "Tagesbudget" }
        assertTrue("Tagesbudget label must not be squeezed to zero width", dayBudgetLabel.width > 50)

        panel.dismiss()
        root.press("Einstellungen")
        val settingsPanel = ShadowDialog.getLatestDialog()
        assertTrue(settingsPanel.content().hasText("Kosten & Kontrolle"))
        root.capture("settings-api", settingsPanel)
    }

    @Test @Config(qualifiers = "de-rDE-w320dp-h568dp-xhdpi")
    fun homeCostBarFitsNarrowPhoneWithoutClipping() {
        val activity = start()
        seedDemoCosts()
        configureDemoApiCatalog()
        val root = activity.content()
        val costBar = root.elements().first { it.contentDescription == "Kosten und Budgetkontrolle öffnen" }
        root.capture("home-costs-narrow")
        val rect = android.graphics.Rect()
        assertTrue(costBar.getGlobalVisibleRect(rect))
        assertTrue(rect.left >= 0 && rect.right <= root.width)
    }

    @Test @Config(qualifiers = "de-rDE-w892dp-h412dp-xxhdpi")
    fun homeCostBarFitsLandscapeWithoutClipping() {
        val activity = start()
        seedDemoCosts()
        configureDemoApiCatalog()
        val root = activity.content()
        val costBar = root.elements().first { it.contentDescription == "Kosten und Budgetkontrolle öffnen" }
        root.capture("home-costs-landscape")
        val rect = android.graphics.Rect()
        assertTrue(costBar.getGlobalVisibleRect(rect))
        assertTrue(rect.left >= 0 && rect.right <= root.width && rect.bottom <= root.height)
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
