package dev.t3talk

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "de-rDE-w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantWindowTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val api = DemoApi()

    private class TestAssistantWindow(
        context: Context,
        bringToFront: (Context, Intent) -> Boolean = { _, _ -> true },
    ) : AssistantWindow(context, bringToFront) {
        var hides = 0
        var finishes = 0
        val assistantIntents = mutableListOf<Intent>()
        var failAssistantActivity = false

        override fun hide() {
            hides++
            onHide()
        }

        override fun finish() {
            finishes++
            onDestroy()
        }

        override fun startAssistantActivity(intent: Intent) {
            if (failAssistantActivity) throw SecurityException("blocked")
            assistantIntents += intent
        }
    }

    @Before
    fun setUp() {
        Talk.initialize(app)
        until { !Talk.loading }
        advance(50)
        withCatalog(api)
        Talk.layout(small = true, acrossApps = true)
        Talk.foreground = false
        Talk.resumed = false
        Talk.assistantVisible = false
        Talk.floatingVisible = false
        Talk.overlayChanged = null
        Talk.assistantChanged = null
        Talk.changed = null
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        ShadowSettings.setCanDrawOverlays(false)
    }

    @After
    fun tearDown() {
        Talk.cancelForegroundRelease()
        Talk.call?.close()
        Talk.call = null
        Talk.serviceStarted()
        Talk.foreground = false
        Talk.resumed = false
        Talk.assistantVisible = false
        Talk.floatingVisible = false
        Talk.overlayChanged = null
        Talk.assistantChanged = null
        Talk.changed = null
        Talk.api = null
        Talk.catalog = null
        Talk.error = null
        Talk.layout(small = true, acrossApps = true)
        ShadowSettings.setCanDrawOverlays(false)
    }

    @Test
    fun fullscreenModeFallsBackToStartAssistantActivityWhenBringToFrontIsSilentlyBlocked() {
        Talk.layout(small = false)
        val attempted = mutableListOf<Intent>()
        // Simulate Android 14+ BAL silently aborting AppTask/Context.startActivity (no exception, Activity never resumes).
        val session = TestAssistantWindow(app) { _, intent ->
            attempted += intent
            true
        }
        session.onCreateContentView()
        session.onShow(Bundle(), 0)
        advance(50)

        assertEquals(1, attempted.size)
        assertEquals(Intent.ACTION_ASSIST, attempted.single().action)
        assertEquals("Assistant window must stay visible until MainActivity actually resumes", 0, session.hides)
        assertTrue(session.assistantIntents.isEmpty())

        // After the verification window elapses without MainActivity resuming, fall back to startAssistantActivity().
        advance(AssistantWindow.OPEN_VERIFY_MS)
        assertEquals(1, session.assistantIntents.size)
        assertEquals(Intent.ACTION_ASSIST, session.assistantIntents.single().action)
        assertEquals(0, session.hides)

        // Once MainActivity actually reaches onResume(), hide cleanly.
        Talk.foreground = true
        Talk.resumed = true
        advance(20)
        assertEquals(1, session.hides)
        assertFalse(Talk.assistantVisible)
    }

    @Test
    fun fullscreenModeStaysSingleTaskWhenBringToFrontResumesActivity() {
        Talk.layout(small = false)
        val session = TestAssistantWindow(app) { _, _ ->
            Talk.foreground = true
            Talk.resumed = true
            true
        }
        session.onCreateContentView()
        session.onShow(Bundle(), 0)
        advance(50)

        assertEquals(1, session.hides)
        assertTrue("startAssistantActivity must not be called when single-task launch succeeded", session.assistantIntents.isEmpty())
    }

    @Test
    fun openDoesNotHideIntoBlankScreenOrLoopWhenAllLaunchPathsFail() {
        Talk.layout(small = false)
        var attempts = 0
        val session = TestAssistantWindow(app) { _, _ ->
            attempts++
            false
        }
        session.failAssistantActivity = true
        session.onCreateContentView()
        session.onShow(Bundle(), 0)
        advance(50)

        assertEquals(1, attempts)
        assertEquals("Must not hide assistant surface when launching MainActivity failed", 0, session.hides)
        assertNotNull(Talk.error)
        assertTrue(Talk.assistantVisible)

        // Further UI updates must not trigger an infinite open() loop.
        Talk.notifyUi()
        advance(AssistantWindow.OPEN_VERIFY_MS * 2)
        assertEquals(1, attempts)
        assertEquals(0, session.hides)
    }

    @Test
    fun transientCloseSystemDialogsRightAfterShowDoesNotHideConnectingCard() {
        val session = TestAssistantWindow(app)
        session.onCreateContentView()
        session.onShow(Bundle(), 0)
        advance(50)

        // Side-key invocation started CallService.
        val started = shadowOf(app).nextStartedService
        assertEquals(CallService.START, started.action)

        // OEM / Android power-button assist gesture emits closeSystemDialogs right after onShow.
        session.onCloseSystemDialogs()
        assertEquals("Transient closeSystemDialogs right after onShow must not hide card", 0, session.hides)
        assertTrue(Talk.assistantVisible)

        // Later user Home press after the grace window hides the assistant window normally.
        advance(AssistantWindow.CLOSE_DIALOGS_GRACE_MS + 50)
        session.onCloseSystemDialogs()
        assertEquals(1, session.hides)
        assertFalse(Talk.assistantVisible)
    }

    @Test
    fun staleOrPausedForegroundFlagDoesNotHideCompactCard() {
        // Simulate MainActivity started but paused (not actually resumed on top).
        Talk.foreground = true
        Talk.resumed = false

        val session = TestAssistantWindow(app)
        session.onCreateContentView()
        session.onShow(Bundle(), 0)
        advance(50)

        assertEquals(CallService.START, shadowOf(app).nextStartedService.action)
        val live = DemoPeer().newCall(api)
        Talk.serviceStarted()
        Talk.call = live
        Talk.notifyUi()
        advance(50)

        assertEquals("Compact card must stay visible when MainActivity is not resumed", 0, session.hides)
        assertTrue(Talk.assistantVisible)

        // Once MainActivity actually resumes, hide the assistant card so only one surface is shown.
        Talk.resumed = true
        advance(50)
        assertEquals(1, session.hides)
    }

    @Test
    fun configChangeForegroundReleaseClearsStaleFlagWhenActivityDoesNotRestart() {
        Talk.foreground = true
        Talk.resumed = false
        Talk.changed = null
        Talk.releaseForegroundIfUnclaimed()

        advance(600)
        assertTrue(Talk.foreground)

        advance(700)
        assertFalse("Stale foreground flag must be cleared when no new MainActivity claims it", Talk.foreground)
    }

    @Test
    fun missingCatalogInCompactModeRetriesRefreshAndStartsCallDirectly() {
        Talk.catalog = null
        Talk.loading = false
        Talk.error = "Server nicht erreichbar."

        var opened = 0
        val session = TestAssistantWindow(app) { _, _ -> opened++; true }
        session.onCreateContentView()
        session.onShow(Bundle(), 0)
        until { Talk.catalog != null }
        advance(50)

        assertEquals("Should refresh catalog in place rather than prematurely opening MainActivity", 0, opened)
        assertEquals(0, session.hides)
        val started = shadowOf(app).nextStartedService
        assertNotNull(started)
        assertEquals(CallService.START, started.action)
    }

    @Test
    fun trustedAssistantCardStaysVisibleUntilHideThenHandsOffToFloatingOverlay() {
        ShadowSettings.setCanDrawOverlays(true)
        Talk.layout(small = true, acrossApps = true)
        val live = DemoPeer().newCall(api)
        Talk.call = live
        Talk.overlayChanged = {
            Talk.floatingVisible = !Talk.assistantVisible && Talk.call != null && !Talk.foreground
        }

        val session = TestAssistantWindow(app)
        session.onCreateContentView()
        session.onShow(Bundle(), 0)
        advance(50)

        // Stay in the trusted TYPE_VOICE_INTERACTION surface on side-button launch rather than
        // prematurely hiding into TYPE_APPLICATION_OVERLAY (which HyperOS can silently suppress).
        assertEquals(0, session.hides)
        assertTrue(Talk.assistantVisible)
        assertFalse(Talk.floatingVisible)

        // When the user leaves the assistant (e.g. Home / app switch -> onHide), FloatingCall takes over.
        session.onHide()
        assertFalse(Talk.assistantVisible)
        assertTrue(Talk.floatingVisible)
    }

    @Test
    fun assistantTraceRecordsBoundedLocalEventsAndRendersInDiagnostics() {
        AssistantTrace.clear(app)
        val session = TestAssistantWindow(app)
        session.onCreateContentView()
        session.onShow(Bundle(), 0)
        advance(50)

        val lines = AssistantTrace.lines(app)
        assertTrue("Expected assistant trace lines", lines.any { "vis.onShow" in it })
        assertTrue(lines.any { "vis.startCall ok" in it })

        val report = AssistantTrace.report(app, isDefaultAssistant = true)
        assertTrue("Report should include version and role", "Role=assistant" in report)
        assertTrue("Report should include trace entries", "vis.onShow" in report)
        assertFalse("Report must never include server URLs", "example.org" in report)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.diagnostics()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            assertNotNull(dialog)
            val root = dialog.window!!.decorView
            val texts = mutableListOf<String>()
            fun walk(v: View) {
                if (v is android.widget.TextView) texts += v.text.toString()
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(root)
            assertTrue(texts.any { it.contains("Assistent & Seitentaste") })
            assertTrue(texts.any { it.contains("Diagnose kopieren") })
            assertTrue(texts.any { it.contains("vis.onShow") })
        } finally {
            controller.pause().stop().destroy()
            AssistantTrace.clear(app)
        }
    }

    @Test
    fun initialCardLayoutCentersHorizontallyAndHandlesZeroMeasuredHeight() {
        val session = TestAssistantWindow(app)
        val root = session.onCreateContentView() as FrameLayout
        val bar = root.getChildAt(0)
        val params = bar.layoutParams as FrameLayout.LayoutParams
        val displayWidth = app.resources.displayMetrics.widthPixels

        assertEquals((displayWidth - params.width) / 2, params.leftMargin)
        assertTrue("Initial topMargin must stay visible on screen", params.topMargin in 1 until app.resources.displayMetrics.heightPixels)

        // Even if bar.measuredHeight is 0 on first layout, initialBarTop must fall back safely.
        val fallbackTop = app.initialBarTop(2400, 0, bottomInset = 96)
        assertTrue("Fallback top must keep card well above bottom edge", fallbackTop < 2400 - app.dp(150))

        // Lay out root and ensure posted reposition runs without throwing.
        val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)
        root.measure(wSpec, hSpec)
        root.layout(0, 0, 1080, 2400)
        advance(50)
        val updated = bar.layoutParams as FrameLayout.LayoutParams
        assertEquals((1080 - updated.width) / 2, updated.leftMargin)
        assertTrue(updated.topMargin in 1 until (2400 - bar.measuredHeight))
    }

    @Test
    fun compactStartInMainActivityDoesNotMinimizeWhenFloatingOverlayIsUnavailable() {
        ShadowSettings.setCanDrawOverlays(true)
        Talk.layout(small = true, acrossApps = true)
        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(app, MainActivity::class.java).setAction(Intent.ACTION_ASSIST),
        ).setup()
        val activity = controller.get()
        try {
            advance(50)
            // Start call, but leave Talk.overlayChanged == null (FloatingCall unavailable).
            Talk.serviceStarted()
            Talk.call = DemoPeer().newCall(api)
            Talk.notifyUi()
            advance(50)

            assertFalse("MainActivity must stay visible when FloatingCall is unavailable", activity.isFinishing)
            assertTrue("MainActivity should remain in foreground", Talk.foreground && Talk.resumed)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
