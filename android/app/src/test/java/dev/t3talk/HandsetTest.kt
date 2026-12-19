package dev.t3talk

import android.Manifest
import android.app.Application
import android.app.Dialog
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

/**
 * Render the same Activity and dialogs shipped in the APK with Android's native graphics.
 * Screenshots are build outputs for manual inspection, never captured from a user's phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "de-rDE-w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class HandsetTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private var screen: ActivityController<MainActivity>? = null
    private val api = DemoApi()
    private fun start(intent: Intent = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN)): MainActivity {
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        screen = controller
        until { !Talk.loading }
        advance(50)
        return controller.get()
    }

    @After fun reset() {
        Talk.call?.close()
        Talk.call = null
        Talk.previous = null
        if (screen != null) Talk.chooseBoost(SpeakerBoost.OFF)
        Talk.serviceStarted()
        screen?.pause()?.stop()?.destroy()
        Talk.api = null
        Talk.catalog = null
        Talk.jobs = emptyList()
        Talk.activeCount = 0
        Talk.target = null
        Talk.error = null
    }

    @Test fun updatesAreOptInAndCompareServiceAndAppIndependently() {
        val activity = start()
        withCatalog(api)
        var requests = 0
        val installed = BuildConfig.VERSION_NAME.substringBefore('-')
        val latest = ReleaseVersion.parse(installed)!!.let { it.copy(minor = it.minor + 1, patch = 0) }
        Talk.api = object : TalkApi by api {
            override fun serviceVersion() = latest.toString()
        }
        activity.updates { requests++; latest }
        val panel = ShadowDialog.getLatestDialog()
        val view = panel.content()
        assertEquals(0, requests)
        view.press("Nach Updates suchen")
        until { view.hasText("Erneut prüfen") }
        assertEquals(1, requests)
        assertTrue(view.hasText("$installed · Update auf $latest verfügbar"))
        assertTrue(view.hasText("$latest · Aktuell"))
        activity.content().capture("updates", panel)
        view.press("Release auf GitHub öffnen")
        assertEquals("https://github.com/ssalentin/purpleprompt/releases/tag/v$latest",
            shadowOf(activity).nextStartedActivity.dataString)
    }

    @Test fun oldServicesAndOfflineChecksNeverClaimToBeCurrent() {
        val activity = start()
        withCatalog(api)
        activity.updates { error("private.example.org") }
        val view = ShadowDialog.getLatestDialog().content()
        view.press("Nach Updates suchen")
        until { view.hasText("Erneut prüfen") }
        assertTrue(view.hasText("Version unbekannt. Ältere Dienste melden keine Version."))
        assertTrue(view.hasText("GitHub konnte nicht geprüft werden. Prüfe dein Netz oder versuche es später."))
        assertFalse(view.elements().filterIsInstance<TextView>().any {
            it.text.contains("Aktuell") || it.text.contains("private.example.org")
        })
    }

    @Test fun directUpdatesSkipServiceAndWorkWithoutPairing() {
        val activity = start()
        fun checkAppOnly() {
            activity.updates { ReleaseVersion(0, 1, 0) }
            val view = ShadowDialog.getLatestDialog().content()
            view.press("Nach Updates suchen")
            until { view.hasText("Erneut prüfen") }
            assertFalse(view.hasText("Sprachdienst"))
            assertTrue(view.hasText("Release auf GitHub öffnen"))
        }
        checkAppOnly()
        withCatalog(api)
        Talk.catalog = api.catalog().copy(mode = "android")
        checkAppOnly()
    }

    @Test fun diagnosticsWorkBeforePairingAndDoNotStartACall() {
        val root = start().content()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        fun panel() = ShadowDialog.getLatestDialog().content()
        root.elements().first { it.contentDescription == "Einstellungen" }.performClick()
        panel().press("Diagnose")
        assertTrue(panel().hasText("Keine Verbindung eingerichtet"))
        assertTrue(panel().hasText("In den App-Einstellungen erlauben"))
        assertNull(Talk.call)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun diagnosticsUseAFreshReadAndRedactErrorsEvenWithACachedCatalog() {
        val activity = start()
        withCatalog(api)
        var reads = 0
        Talk.api = object : TalkApi by api {
            override fun checkAccess(): String {
                if (++reads == 1) throw Problem("t3_auth", "private.example.org")
                return "chatgpt"
            }
        }
        activity.diagnostics()
        val p = ShadowDialog.getLatestDialog()
        val view = p.content()
        view.press("Verbindung prüfen")
        until { view.hasText("Prüfe die MCP-Freigabe in T3 Code.") }
        assertFalse(view.elements().filterIsInstance<TextView>().any { it.text.contains("private.example.org") })
        view.press("Erneut prüfen")
        until { view.hasText("Stimmen abgerufen. Audio bleibt ungeprüft.") }
        assertTrue(view.hasText("Projektliste abgerufen"))
        assertFalse(view.hasText("Prüfe die MCP-Freigabe in T3 Code."))
        assertEquals(2, reads)
        assertTrue(api.submitted.isEmpty())
        assertNull(Talk.call)
        activity.content().capture("diagnostics", p)
    }

    @Test fun directDiagnosticsOnlyCheckPhoneSpeechAndT3() {
        val activity = start()
        withCatalog(api)
        Talk.catalog = api.catalog().copy(mode = "android")
        Talk.api = object : TalkApi by api {
            override fun checkAccess() = "android"
            override fun voices(language: String, apply: String?): VoiceList = error("No voice service")
        }
        activity.diagnostics()
        val panel = ShadowDialog.getLatestDialog().content()
        panel.press("Verbindung prüfen")
        until { panel.hasText("Erneut prüfen") }
        assertTrue(panel.hasText("T3 Code · Direkt"))
        assertTrue(panel.hasText("Android-Spracherkennung"))
        assertTrue(panel.hasText("Android-Sprachausgabe"))
        assertFalse(panel.hasText("GPT-Live · ChatGPT"))
    }

    @Test fun androidVoiceCanReuseAPairingAndReturnToLiveWithoutMovingTheMain() {
        val root = start().content()
        api.mainThreads["personal"] = "three"
        withCatalog(api)
        Talk.chooseDefault("personal", false)
        val initial = Talk.current
        assertFalse(Talk.androidVoice)
        assertFalse(Talk.directConnection)
        root.elements().first { it.contentDescription == "Einstellungen" }.performClick()
        fun panel() = ShadowDialog.getLatestDialog().content()
        panel().press("Sprachmodus")
        assertTrue(panel().hasText("GPT-Live"))
        root.capture("voice-mode", ShadowDialog.getLatestDialog())
        panel().press("Android-Stimme")
        assertTrue(Talk.androidVoice)
        assertFalse(Talk.directConnection)
        assertEquals("chatgpt", Talk.catalog?.mode)
        assertSame(api, Talk.api)
        assertFalse(api.revoked)
        assertEquals("three", Talk.mainId)
        assertTrue(app.getSharedPreferences("talk", 0).getBoolean("phoneFallback", false))
        assertFalse(panel().hasText("Audio-Boost"))
        panel().press("Sprachmodus")
        panel().press("GPT-Live")
        assertFalse(Talk.androidVoice)
        assertTrue(panel().hasText("Audio-Boost"))
        assertEquals(initial, Talk.current)
        assertEquals("three", Talk.mainId)
        assertSame(api, Talk.api)
        assertFalse(api.revoked)
        assertTrue(api.submitted.isEmpty())
        assertNull(Talk.call)
    }

    @Test fun fallbackSignInRequiresAnExplicitMcpUrlAndBrowserApproval() {
        val a = start()
        val root = a.content()
        root.press("Purple Prompt einrichten")
        val welcome = ShadowDialog.getLatestDialog()
        val menu = welcome.content()
        val clipboard = a.getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("example", "https://talk.example.org/#pair=local_example_test"))
        menu.press("Einfügen")
        menu.press("Mit T3 verbinden")
        assertTrue(menu.hasText("Gib die vollständige HTTPS-Adresse mit /mcp am Ende ein."))
        assertNull(Talk.api)
        assertFalse(Talk.awaitingBrowser)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("example", "https://t3.example.org/mcp"))
        menu.press("Einfügen")
        menu.press("Mit T3 verbinden")
        val confirm = ShadowDialog.getLatestDialog()
        assertTrue(confirm.content().hasText("https://t3.example.org/mcp"))
        assertTrue(confirm.content().hasText("Im Browser anmelden"))
        confirm.dismiss()
        assertFalse(Talk.awaitingBrowser)
        assertNull(Talk.api)
        assertNull(Talk.call)
    }

    @Test fun noSilentPairOrVoiceStartFromExternalIntents() {
        val link = "t3talk://pair?server=https%3A%2F%2Ftalk.example.org&code=demo_ticket_123"
        val a = start(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setComponent(ComponentName(app, "dev.t3talk.Launcher")))
        assertNull(Talk.api)
        assertNull(Talk.call)
        assertNull(a.intent.data)
        val confirm = ShadowDialog.getLatestDialog()
        assertTrue(confirm.isShowing)
        assertNotNull(confirm.content().text("https://talk.example.org"))
        assertFalse(confirm.content().elements().filterIsInstance<TextView>().any { it.text.contains("demo_ticket") })
        confirm.dismiss()
        val fakeAssist = Intent(Intent.ACTION_ASSIST).setComponent(ComponentName(app, "dev.t3talk.Launcher"))
        assertFalse(a.isAssistantIntent(fakeAssist))
        assertTrue(a.isAssistantIntent(Intent(Intent.ACTION_ASSIST).setComponent(ComponentName(app, MainActivity.AssistantComponent))))
        assertTrue(a.isAssistantIntent(Intent(app, MainActivity::class.java).setAction(Intent.ACTION_ASSIST)))
        assertFalse(a.isAssistantIntent(Intent(Intent.ACTION_MAIN).setComponent(ComponentName(app, MainActivity.AssistantComponent))))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun assistantStartsForegroundConversationOnlyAfterMicGrant() {
        val a = start()
        withCatalog(api)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val assist = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_ASSIST)
        screen!!.newIntent(assist)
        val req = shadowOf(a).lastRequestedPermission
        assertTrue(req.requestedPermissions.contains(Manifest.permission.RECORD_AUDIO))
        assertNull(shadowOf(app).nextStartedService)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        a.onRequestPermissionsResult(req.requestCode, req.requestedPermissions, IntArray(req.requestedPermissions.size))
        val intent = shadowOf(app).nextStartedService
        assertEquals(CallService.START, intent.action)
        assertEquals(CallService::class.java.name, intent.component?.className)
        screen!!.newIntent(assist)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun oneStartPerInvocationIncludingRapidReentryAndRotation() {
        val a = start()
        withCatalog(api)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        val assist = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_ASSIST)
        repeat(3) { screen!!.newIntent(assist) }
        assertEquals(CallService.START, shadowOf(app).nextStartedService.action)
        assertNull(shadowOf(app).nextStartedService)
        Talk.serviceStarted()
        val peer = DemoPeer()
        val live = peer.newCall(api)
        Talk.call = live
        live.start()
        until { live.listening }
        screen!!.newIntent(assist)
        assertSame(live, Talk.call)
        assertNull(shadowOf(app).nextStartedService)
        live.close()
        Talk.call = null
        // No debounce window that would lose a genuine new side key press.
        screen!!.newIntent(assist)
        assertEquals(CallService.START, shadowOf(app).nextStartedService.action)
        assertNull(shadowOf(app).nextStartedService)
        val saved = android.os.Bundle()
        screen!!.saveInstanceState(saved)
        assertFalse(saved.getBoolean("pendingStart"))
        assertTrue(Talk.starting)
        advance(5100)
        assertTrue(Talk.blockedStart)
        assertFalse(Talk.starting)
        Talk.start(a)
        assertEquals(CallService.START, shadowOf(app).nextStartedService.action)
        assertFalse(Talk.blockedStart)
    }

    @Test fun cameraRequiresConsentAndStopsWhenLeavingTheConversation() {
        val activity = start()
        screen!!.windowFocusChanged(true)
        withCatalog(api)
        Talk.cameraControl("chatgpt", CameraControl.ASK)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val root = activity.content()
        val peer = DemoPeer()
        val live = peer.newCall(api)
        Talk.call = live
        live.start()
        until { live.listening }
        advance(8500)
        assertTrue(live.camera.available)
        assertTrue(live.camera.host?.visible == true)
        assertEquals(0, peer.video.starts)
        root.capture("camera-off")
        root.press("Frontkamera einschalten")
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog.isShowing)
        assertEquals(0, peer.video.starts)
        root.capture("camera-consent", dialog)
        dialog.content().press("Mit Sprache und Taste")
        screen!!.windowFocusChanged(true)
        advance(1200)
        assertEquals(Lens.FRONT, peer.video.started)
        assertTrue(live.camera.sending)
        until { live.camera.checks.status == SceneStatus.CURRENT }
        assertEquals(1, peer.video.images)
        assertTrue(live.camera.checks.automatic)
        assertTrue(root.hasText("Bild geprüft"))
        assertFalse(root.text("Bild prüfen").isShown)
        root.capture("camera-on")
        live.event("""{"type":"turn.done","turn":{"role":"user","id":"watch","end_ms":8,"transcript":"Szene beobachten."}}""")
        until { live.camera.checks.watching && !live.camera.checks.inspecting }
        advance(5000)
        root.capture("camera-watch")
        root.press("Kamera wechseln")
        assertEquals(Lens.BACK, peer.video.started)
        assertFalse(live.camera.checks.watching)
        advance(850)
        until { live.camera.checks.status == SceneStatus.CURRENT }
        root.capture("camera-back")
        root.press("Kameralicht einschalten")
        assertTrue(live.camera.lightOn && peer.video.lit)
        root.capture("camera-light-on")
        root.press("Kameralicht ausschalten")
        assertFalse(live.camera.lightOn || peer.video.lit)
        root.press("Kameralicht einschalten")
        root.press("Kamera aus")
        assertFalse(live.camera.lightOn || peer.video.lit)
        assertNull(peer.video.started)
        val mic = root.elements().single { it.contentDescription == "Stummschalten" }
        val camera = root.elements().single { it.contentDescription == "Frontkamera einschalten" }
        assertSame(mic.parent, camera.parent)
        assertEquals(mic.top + mic.height / 2, camera.top + camera.height / 2)
        assertTrue(live.listening)
        root.press("Frontkamera einschalten")
        assertTrue(live.camera.sending)
        screen!!.pause()
        assertNull(peer.video.started)
        screen!!.resume()
        assertFalse(live.camera.active)
        assertTrue(peer.mic)
    }

    @Test @Config(qualifiers = "en-rUS-w412dp-h892dp-xxhdpi")
    fun englishCameraCommandsRespectTouchOnlyAndReleaseThePreview() {
        val root = start().content()
        screen!!.windowFocusChanged(true)
        withCatalog(api)
        Talk.cameraControl("chatgpt", CameraControl.ASK)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val peer = DemoPeer()
        val live = peer.newCall(api)
        Talk.call = live
        live.start()
        until { live.listening }
        advance(8500)
        root.capture("camera-off-en")
        root.press("Turn on front camera")
        val choice = ShadowDialog.getLatestDialog()
        choice.content().press("Touch only")
        screen!!.windowFocusChanged(true)
        advance(1200)
        assertTrue(root.hasText("Front camera · Live"))
        root.capture("camera-on-en")
        fun spoken(id: String, words: String) {
            live.event("""{"type":"turn.done","turn":{"role":"user","id":"$id","end_ms":8,"transcript":"$words"}}""")
        }
        spoken("switch", "Switch camera.")
        spoken("watch", "Watch for changes.")
        assertEquals(Lens.FRONT, peer.video.started)
        assertFalse(live.camera.checks.watching)
        root.press("Switch camera")
        advance(950)
        assertTrue(root.hasText("Rear camera · Live"))
        until { live.camera.checks.status == SceneStatus.CURRENT }
        root.capture("camera-back-en")
        spoken("lamp", "Camera light on.")
        assertFalse(peer.video.lit)
        root.press("Turn camera light on")
        assertTrue(peer.video.lit)
        root.capture("camera-light-on-en")
        spoken("off", "Camera off.")
        assertNull(peer.video.started)
        spoken("on", "Camera on.")
        assertNull(peer.video.started)
        assertTrue(live.listening)
    }

    private fun animateInRealTime() {
        // Robolectric normally runs an entire ValueAnimator on the first vsync.
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
    }

    @Test fun cameraWaitsForRenderedFrameAndClosesWithoutRetainingIt() {
        val root = start().content()
        screen!!.windowFocusChanged(true)
        withCatalog(api)
        Talk.cameraControl("chatgpt", CameraControl.TOUCH, automatic = true)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val peer = DemoPeer()
        val live = peer.newCall(api)
        Talk.call = live
        live.start()
        until { live.listening }
        animateInRealTime()
        val orbit = root.elements().filterIsInstance<Orbit>().first { it.frame != null }
        val frame = checkNotNull(orbit.frame)
        val pending = mutableListOf<() -> Unit>()
        peer.video.render = { pending.add(it) }
        root.press("Frontkamera einschalten")
        advance(750)
        assertEquals(0f, frame.progress)
        root.capture("camera-starting")
        root.press("Kamera aus")
        root.press("Frontkamera einschalten")
        pending.removeFirst()()
        advance(750)
        assertEquals(0f, frame.progress)
        pending.removeFirst()()
        repeat(13) { advance(16) }
        root.capture("camera-opening")
        assertTrue("expected a partial reveal, got ${frame.progress}", frame.progress in 0.01f..0.99f)
        advance(680)
        assertEquals(1f, frame.progress)
        root.press("Kamera aus")
        assertNull(peer.video.started)
        advance(95)
        root.capture("camera-closing")
        advance(650)
        assertEquals(0f, frame.progress)
        assertTrue(live.listening)

        val scale = android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.java)
        val initial = android.animation.ValueAnimator.getDurationScale()
        try {
            scale.invoke(null, 0f)
            assertFalse(android.animation.ValueAnimator.areAnimatorsEnabled())
            root.press("Frontkamera einschalten")
            pending.removeFirst()()
            assertEquals(1f, frame.progress)
            root.press("Kamera aus")
            assertEquals(0f, frame.progress)
        } finally {
            scale.invoke(null, initial)
        }
    }

    @Test fun recordProjectSwitchDemo() {
        org.junit.Assume.assumeTrue(System.getenv("TALK_DEMO") == "1")
        val root = start().content()
        screen!!.windowFocusChanged(true)
        withCatalog(api)
        Talk.catalog = api.catalog().copy(projects = api.catalog().projects + Project("learn", "Learning"))
        val live = DemoPeer().newCall(api)
        Talk.call = live
        live.start()
        until { live.listening }
        animateInRealTime()
        val dir = File("build/project-switch-frames").apply { mkdirs() }
        val w = root.resources.displayMetrics.widthPixels
        val h = root.resources.displayMetrics.heightPixels
        fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
        val bmp = Bitmap.createBitmap(720, 1560, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp).apply { scale(720f / w, 1560f / h) }
        val start = android.os.SystemClock.elapsedRealtime()
        for (i in 0 until 150) {
            if (i == 30 || i == 93) {
                val name = if (i == 30) "Learning" else "Webshop"
                live.event("""{"type":"turn.done","turn":{"role":"user","id":"switch$i","end_ms":${i * 1000 / 30},"transcript":"Wechsle zu $name."}}""")
            }
            if (i in 6..28 || i in 69..91) live.level((.4 + .25 * kotlin.math.sin(.47 * i)).toFloat())
            val next = start + (i + 1L) * 1000 / 30
            advance((next - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            root.measure(exact(w), exact(h))
            root.layout(0, 0, w, h)
            root.draw(canvas)
            File(dir, "%03d.png".format(java.util.Locale.ROOT, i)).outputStream().use {
                check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            if (i == 36) assertEquals("learn", Talk.projectId)
        }
        bmp.recycle()
        assertEquals("shop", Talk.projectId)
        assertTrue(api.submitted.isEmpty())
    }

    @Test fun recordCameraDemo() {
        org.junit.Assume.assumeTrue(System.getenv("TALK_DEMO") == "1")
        val root = start().content()
        screen!!.windowFocusChanged(true)
        withCatalog(api)
        Talk.cameraControl("chatgpt", CameraControl.VOICE, automatic = true)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val peer = DemoPeer()
        val live = peer.newCall(api)
        Talk.call = live
        live.start()
        until { live.listening }
        animateInRealTime()
        val dir = File("build/camera-frames").apply { mkdirs() }
        val w = root.resources.displayMetrics.widthPixels
        val h = root.resources.displayMetrics.heightPixels
        fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
        val bmp = Bitmap.createBitmap(720, 1560, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp).apply { scale(720f / w, 1560f / h) }
        var first: (() -> Unit)? = null
        peer.video.render = { first = it }
        val start = android.os.SystemClock.elapsedRealtime()
        for (i in 0 until 180) {
            when (i) {
                29 -> live.event("""{"type":"turn.done","turn":{"role":"user","id":"start","end_ms":967,"transcript":"Rückkamera an."}}""")
                39 -> checkNotNull(first)()
                70 -> live.camera.command(CameraCommand.LIGHT_ON, voice = false)
                71 -> assertTrue(peer.video.lit)
                113 -> live.camera.command(CameraCommand.LIGHT_OFF, voice = false)
                114 -> assertFalse(peer.video.lit)
                135 -> live.event("""{"type":"turn.done","turn":{"role":"user","id":"stop","end_ms":4500,"transcript":"Kamera aus."}}""")
            }
            val level = (.34 + .22 * kotlin.math.sin(.33 * i) + .21 * kotlin.math.sin(.77 * i)).toFloat()
            if (i in 6..25 || i in 115..133) live.level(level)
            if (i in 66..99) live.playback(level)
            val next = start + (i + 1L) * 1000 / 30
            advance((next - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            root.measure(exact(w), exact(h))
            root.layout(0, 0, w, h)
            root.draw(canvas)
            File(dir, "%03d.png".format(java.util.Locale.ROOT, i)).outputStream().use {
                check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        bmp.recycle()
        assertTrue(live.listening)
        assertFalse(live.camera.active)
    }

    @Test fun legacyPermissionNeedsANewChoiceAndManualModeKeepsImagesLocal() {
        val root = start().content()
        screen!!.windowFocusChanged(true)
        withCatalog(api)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        Talk.cameraControl("chatgpt", CameraControl.TOUCH)
        assertNull(Talk.automaticCamera)
        val peer = DemoPeer()
        val live = peer.newCall(api)
        Talk.call = live
        live.start()
        until { live.listening }
        root.press("Frontkamera einschalten")
        val consent = ShadowDialog.getLatestDialog()
        assertTrue(consent.isShowing)
        assertEquals(0, peer.video.starts)
        val automatic = consent.content().text("Bilder automatisch prüfen") as android.widget.CheckBox
        assertTrue(automatic.isChecked)
        automatic.performClick()
        assertFalse(automatic.isChecked)
        consent.content().press("Nur per Taste")
        screen!!.windowFocusChanged(true)
        advance(70000)
        assertTrue(live.camera.sending)
        assertEquals(false, Talk.automaticCamera)
        assertEquals(0, peer.video.frames)
        root.press("Kameraoptionen")
        root.press("Bild prüfen")
        until { live.camera.checks.status == SceneStatus.CURRENT }
        assertEquals(1, peer.video.images)
        root.press("Kamera aus")
        root.press("Frontkamera einschalten")
        advance(1200)
        assertTrue(live.camera.sending)
        assertEquals(1, peer.video.images)
    }

    @Test fun cameraPermissionDoesNotSurviveCancellationOrStartByItself() {
        val activity = start()
        screen!!.windowFocusChanged(true)
        withCatalog(api)
        shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        Talk.cameraControl("chatgpt", CameraControl.TOUCH, automatic = true)
        val peer = DemoPeer()
        val live = peer.newCall(api)
        Talk.call = live
        live.start()
        until { live.listening }
        val root = activity.content()
        live.camera.command(CameraCommand.FRONT)
        assertFalse(live.camera.active)
        root.press("Frontkamera einschalten")
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.CAMERA), request.requestedPermissions.toList())
        assertFalse(live.camera.active)
        live.camera.command(CameraCommand.OFF)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(0))
        assertFalse(live.camera.active)
        assertEquals(0, peer.video.starts)
        root.press("Frontkamera einschalten")
        assertTrue(live.camera.sending)
        live.camera.command(CameraCommand.FLIP)
        assertEquals(Lens.FRONT, live.camera.lens)
        live.camera.command(CameraCommand.WATCH)
        assertFalse(live.camera.checks.watching)
        screen!!.windowFocusChanged(false)
        assertFalse(live.camera.active)
        screen!!.windowFocusChanged(true)
        assertEquals(1, peer.video.starts)
    }

    @Test fun speakerBoostChangesOnlyReceivedSpeechAndOnlyOnTheSpeaker() {
        val a = start()
        withCatalog(api)
        val root = a.content()
        val peer = DemoPeer()
        val live = peer.newCall(api)
        Talk.call = live
        live.start()
        until { live.listening }
        assertEquals(android.media.AudioManager.STREAM_VOICE_CALL, a.volumeControlStream)
        live.route = "Lautsprecher"
        assertEquals(1.0, peer.gain, 0.00001)
        root.elements().first { it.contentDescription == "Einstellungen" }.performClick()
        ShadowDialog.getLatestDialog().content().press("Audio-Boost")
        root.capture("boost", ShadowDialog.getLatestDialog())
        ShadowDialog.getLatestDialog().content().press("+6 dB")
        assertTrue(live.boosted)
        assertEquals(1.995262, peer.gain, 0.00001)
        assertEquals(6, a.getSharedPreferences("talk", 0).getInt("speakerBoost", -1))
        assertTrue(peer.mic)
        for (route in listOf("Hörer", "Kopfhörer", "Bluetooth (Auto)", "USB-Headset", "Hörgerät", "")) {
            live.route = route
            assertEquals(1.0, peer.gain, 0.0)
            assertFalse(live.boosted)
            live.route = "Lautsprecher"
            assertEquals(1.995262, peer.gain, 0.00001)
        }
        live.navigation(true)
        Talk.chooseBoost(SpeakerBoost.MEDIUM)
        assertFalse(peer.playing)
        live.navigation(false)
        assertEquals(1.412538, peer.gain, 0.00001)
        Talk.chooseBoost(SpeakerBoost.OFF)
        assertEquals(1.0, peer.gain, 0.0)
        assertSame(live, Talk.call)
        assertTrue(peer.mic && peer.playing)
        assertEquals(SpeakerBoost.OFF, SpeakerBoost.fromDb(50))
        live.close()
        Talk.call = null
        Talk.notifyUi()
        assertEquals(android.media.AudioManager.USE_DEFAULT_STREAM_TYPE, a.volumeControlStream)
    }

    @Test fun shortcutsAndJobsAreVoiceOnly() {
        val root = start().content()
        withCatalog(api)
        fun checkVoiceOnly(view: View) {
            assertFalse(view.elements().any { it is android.widget.EditText })
            assertFalse(view.hasText("Schreiben"))
            assertFalse(view.hasText("In diesem Thread schreiben"))
        }
        checkVoiceOnly(root)
        root.elements().single { it.contentDescription == "Stimme und Gespräch" }.performClick()
        val voice = ShadowDialog.getLatestDialog()
        checkVoiceOnly(voice.content())
        voice.dismiss()
        root.press("Aufträge und Verlauf")
        val jobs = ShadowDialog.getLatestDialog()
        until { jobs.content().hasText(api.jobs.first().title) }
        checkVoiceOnly(jobs.content())
        jobs.content().press(api.jobs.first().title)
        val details = ShadowDialog.getLatestDialog()
        until { details.content().hasText("Hier weitersprechen") }
        checkVoiceOnly(details.content())
    }

    @Test fun mainRunShowsTheSameQuestionOnTheCallCardInTheListAndAfterDetailRefresh() {
        val root = start().content()
        withCatalog(api)
        val call = DemoPeer().newCall(api)
        Talk.call = call
        call.start()
        until { call.listening }
        val job = api.jobs[2].copy(title = "Purple Prompt · Personal Assistant", status = "running",
            activity = listOf(ActivityLine("", "", "assistant_message", status = "running")))
        val question = dev.t3talk.direct.callHeading("Ähm, welche Bücher von Terry Pratchett habe ich noch nicht gelesen?")
        assertEquals("Welche Bücher von Terry Pratchett habe ich noch nicht gelesen?", question)
        val start = Dispatch(job.id, job.runId, "Gestartet", true, job.projectId,
            main = true, title = job.title, subject = question)
        val done = job.copy(runId = "previous", status = "completed")
        val prior = call.jobs.accepted(start.copy(runId = done.runId, subject = "Termine für heute"),
            done.title, Selection(job.projectId, null))
        call.jobs.observed(prior, done)
        val key = call.jobs.accepted(start, job.title, Selection(job.projectId, null))
        call.jobs.observed(key, job)
        api.result = job
        Talk.notifyUi()
        advance(250)
        assertTrue(root.hasText(question))
        root.capture("task-title")
        val layout = root.text(question).layout
        assertTrue(layout.lineCount in 1..2)
        assertEquals(0, layout.getEllipsisCount(layout.lineCount - 1))
        root.press("1 läuft")
        val list = ShadowDialog.getLatestDialog().content()
        assertFalse("Same-thread prior run must not appear as a duplicate row", list.hasText("Termine für heute"))
        list.press(question)
        val details = ShadowDialog.getLatestDialog().content()
        until { details.hasText("Hier weitersprechen") }
        assertTrue(details.hasText(question))
        assertFalse(details.hasText(job.title))
    }

    @Test fun aMisheardNameDoesNotSurviveOnTheCardOrInAnOpenTask() {
        val root = start().content()
        withCatalog(api)
        val call = DemoPeer().newCall(api)
        Talk.call = call
        call.start()
        until { call.listening }
        val request = "Wurden schon die, ähm, der Beitrag von der Nebel-Gesellschaft gebucht? Für die Autoversicherung."
        val plan = ActivityLine("Ich prüfe die Unterlagen, ob der Kfz-Beitrag schon abgebucht wurde und welcher Anbieter gemeint ist.",
            "", "assistant_message", status = "completed")
        val job = api.jobs[2].copy(status = "running", activity = emptyList())
        val receipt = Dispatch(job.id, job.runId, "OK", true, job.projectId, main = true,
            title = job.title, subject = request.take(58) + "…")
        val key = call.jobs.accepted(receipt, job.title, Talk.current, request)
        call.jobs.observed(key, job)
        api.result = job
        Talk.notifyUi()
        advance(250)
        assertTrue(root.hasText("Beitrag prüfen"))
        root.press("1 läuft")
        val list = ShadowDialog.getLatestDialog().content()
        list.press("Beitrag prüfen")
        val details = ShadowDialog.getLatestDialog().content()
        until { details.hasText("Hier weitersprechen") }
        val update = job.copy(activity = listOf(plan, ActivityLine("internal", "", "dynamic_tool", status = "completed")))
        api.result = update
        call.jobs.observed(key, update)
        Talk.notifyUi()
        advance(3700)
        val refined = "Wurde der Kfz-Beitrag schon abgebucht?"
        until { details.hasText(refined) }
        assertTrue(root.hasText(refined))
        ShadowDialog.getLatestDialog().dismiss()
        root.press("1 läuft")
        assertTrue(ShadowDialog.getLatestDialog().content().hasText(refined))
        assertTrue(CallNotice.current().details.contains(refined))
        assertFalse(CallNotice.current().details.contains("Nebel"))
        assertTrue(call.jobs.spoken().contains(refined))
        root.capture("clarified-question")
        val layout = root.text(refined).layout
        assertTrue(layout.lineCount in 1..2)
        assertEquals(0, layout.getEllipsisCount(layout.lineCount - 1))
    }

    @Test fun projectChangeHighlightsOnlyTheNewDestinationAndClearsAfterRapidSwitches() {
        val root = start().content()
        withCatalog(api)
        val button = root.elements().single { it.contentDescription == "Projekt und Thread wählen" }
        assertNull(button.foreground)
        Talk.chooseProject("personal")
        assertNull(button.foreground)
        root.press("Projekt und Thread wählen")
        ShadowDialog.getLatestDialog().content().press("Webshop")
        assertNotNull(button.foreground)
        root.capture("project-switch")
        assertTrue(root.hasText("Webshop"))
        advance(190)
        val call = DemoPeer().newCall(api)
        Talk.call = call
        call.submit("Wechsle zu Infrastruktur")
        assertTrue(root.hasText("Infrastruktur"))
        advance(200)
        assertEquals(255, button.foreground.alpha)
        advance(1400)
        assertNull(button.foreground)
        Talk.notifyUi()
        call.submit("Wechsle zum Projekt Unbekannt")
        until { call.hint.contains("nicht gefunden") }
        assertNull(button.foreground)
        assertEquals("infra", Talk.projectId)
        assertTrue(api.submitted.isEmpty())
    }

    @Test fun spokenSwitchReplacesVisibleHistoryAndFollowsTheFirstMainThread() {
        val activity = start()
        val root = activity.content()
        api.mainThreads["shop"] = "two"
        withCatalog(api)
        val client = object : TalkApi by api {
            override fun freshCatalog() = api.catalog().copy(projects = api.catalog().projects + Project("learn", "Learning"))
            override fun dispatch(session: String, key: String, target: Selection, message: String, context: String, direct: Boolean): Dispatch {
                api.submitted += target to message
                return Dispatch("lesson", "run", "OK", false, target.projectId, main = true)
            }
        }
        Talk.api = client
        val call = DemoPeer().newCall(client)
        Talk.call = call
        Talk.selectThread(api.jobs.first())
        api.readPage = { thread, _, _, _ -> Dialogue(listOf(Message("m", "Verlauf $thread", true, "", null))) }
        Jobs(activity).detail(api.jobs.first())
        val old = ShadowDialog.getLatestDialog()
        fun panel() = ShadowDialog.getLatestDialog().content()
        call.submit("Wechsle zu Webshop")
        until { panel().hasText("Verlauf two") }
        assertFalse(old.isShowing)
        assertTrue(root.hasText("Webshop"))
        call.submit("Wechsle zu Learning")
        until { panel().hasText("Deine erste Nachricht startet einen neuen Chat.") }
        assertTrue(root.hasText("Learning"))
        assertTrue(root.hasText("Neuer Chat"))
        assertTrue(api.submitted.isEmpty())
        call.submit("Erste Lektion")
        until { panel().hasText("Verlauf lesson") }
        assertEquals("learn", api.submitted.single().first.projectId)
        assertNull(api.submitted.single().first.threadId)
        assertEquals("lesson", Talk.mainId)
        assertEquals("two", Talk.catalog?.mainThreads?.get("shop"))
    }

    @Test fun projectPickerReloadsOnOpenResumeAndAfterOfflineWithoutChangingTheCall() {
        val root = start().content()
        withCatalog(api)
        val fresh = java.util.concurrent.LinkedBlockingQueue<Catalog>()
        val count = java.util.concurrent.atomic.AtomicInteger()
        Talk.api = object : TalkApi by api {
            override fun freshCatalog(): Catalog {
                count.incrementAndGet()
                return fresh.poll() ?: throw java.io.IOException("offline")
            }
        }
        val call = DemoPeer().newCall(Talk.api!!)
        Talk.call = call
        Talk.selectThread(api.jobs.first())
        val original = Talk.current
        fun panel() = ShadowDialog.getLatestDialog().content()
        fun openPicker() = root.press("Projekt und Thread wählen")
        fun added(id: String) = api.catalog().copy(projects = api.catalog().projects + Project(id, id),
            mode = "android", mainThreads = mapOf(id to "main-$id"))
        fresh.add(added("Learning"))
        openPicker()
        until { panel().hasText("Learning") }
        assertTrue(panel().text("Offene Threads").isSelected)
        panel().press("Projekte")
        assertTrue(panel().hasText("Learning"))
        assertEquals("main-Learning", Talk.catalog?.mainThreads?.get("Learning"))
        assertEquals("chatgpt", Talk.catalog?.mode)
        screen!!.pause().stop()
        fresh.add(added("Library"))
        screen!!.start().resume()
        until { panel().hasText("Library") }
        assertFalse(panel().hasText("Learning"))
        ShadowDialog.getLatestDialog().dismiss()
        openPicker()
        until { count.get() == 3 }
        var offline: Boolean? = null
        Talk.refreshProjects { offline = !it }
        until { offline != null }
        assertTrue(offline!!)
        assertTrue(panel().hasText("Library"))
        assertSame(call, Talk.call)
        assertEquals(original, Talk.current)
        assertNull(Talk.error)
        ShadowDialog.getLatestDialog().dismiss()
        fresh.add(added("Recovered"))
        openPicker()
        until { panel().hasText("Recovered") }
        panel().press("Projekte")
        panel().press("Recovered")
        assertEquals("Recovered", Talk.current.projectId)
        assertSame(call, Talk.call)
    }

    @Test fun pickAnyOpenThreadWithoutChangingTheProjectOrStartingTheMicrophone() {
        val root = start().content()
        api.mainThreads["personal"] = "three"
        withCatalog(api)
        val requests = java.util.concurrent.CopyOnWriteArrayList<Triple<String?, Int, Boolean?>>()
        val extra = api.jobs.last().copy(id = "extra", title = "Abgabe für Freitag planen")
        val archived = extra.copy(id = "hidden", title = "Schon abgelegt", settled = true)
        api.listPage = { project, cursor, settled ->
            requests += Triple(project, cursor, settled)
            if (cursor == 0) JobPage(api.jobs + archived, 40, 2)
            else JobPage(listOf(archived, api.jobs.first(), extra), null, 2)
        }
        fun panel() = ShadowDialog.getLatestDialog().content()
        assertFalse(root.elements().any { it.contentDescription == "Offene Threads" })
        root.press("Projekt und Thread wählen")
        assertTrue(panel().hasText("Projekte"))
        panel().press("Offene Threads")
        until { panel().hasText("Weitere Threads") }
        assertEquals(Triple("personal", 0, false), requests.first())
        assertFalse(panel().hasText(api.jobs.first().title))
        assertTrue(panel().hasText(api.jobs[2].title))
        root.capture("project-threads", ShadowDialog.getLatestDialog())
        panel().press("Alle Projekte")
        until { panel().hasText("Weitere Threads") && panel().hasText(api.jobs.first().title) }
        assertFalse(panel().hasText(archived.title))
        assertTrue(panel().hasText(api.jobs[2].title)) // Completed runs remain selectable.
        root.capture("open-threads", ShadowDialog.getLatestDialog())
        panel().press("Weitere Threads")
        until { panel().hasText(extra.title) }
        assertEquals(1, panel().elements().filterIsInstance<TextView>().count { it.text.toString() == api.jobs.first().title })
        panel().press("Webshop")
        until { requests.any { it == Triple("shop", 0, false) } && panel().hasText("Weitere Threads") }
        assertFalse(panel().hasText(api.jobs[2].title))
        panel().press(api.jobs[1].title)
        assertFalse(ShadowDialog.getLatestDialog().isShowing)
        assertEquals("shop", Talk.current.projectId)
        assertEquals("two", Talk.current.threadId)
        assertEquals("personal", Talk.projectId)
        assertEquals("three", Talk.mainId)
        assertFalse(Talk.starting)
        assertNull(Talk.call)
        assertTrue(root.hasText(api.jobs[1].title))
        root.capture("selected-thread")
        root.press("Projekt und Thread wählen")
        panel().press("Zurück zu Personal Assistant")
        assertNull(Talk.current.threadId)
        assertEquals("three", Talk.mainId)
        assertTrue(api.submitted.isEmpty())
    }

    @Test fun crossProjectSideTaskReturnsToThePreviouslySelectedThread() {
        val root = start().content()
        api.mainThreads["personal"] = "three"
        withCatalog(api)
        Talk.selectThread(api.jobs[1])
        val call = DemoPeer().newCall(api)
        Talk.call = call
        call.start()
        until { call.listening }
        root.press("Projekt und Thread wählen")
        val picker = ShadowDialog.getLatestDialog().content()
        picker.press("Purple Prompt")
        picker.press("Separater Auftrag")
        assertTrue(Talk.sideNext)
        assertEquals("talk", Talk.current.projectId)
        assertNull(Talk.current.threadId)
        assertEquals("side", Talk.current.threadMode)
        assertTrue(root.hasText("Separater Auftrag"))
        assertTrue(api.submitted.isEmpty())
        call.submit("Bitte teste den neuen Build.")
        until { api.submitted.size == 1 }
        assertEquals("talk", api.submitted.first().first.projectId)
        assertEquals("side", api.submitted.first().first.threadMode)
        assertEquals("shop", Talk.current.projectId)
        assertEquals("two", Talk.current.threadId)
        assertEquals("personal", Talk.projectId)
        assertEquals("three", Talk.mainId)
        assertTrue(root.hasText(api.jobs[1].title))
        assertTrue(call.listening)
    }

    @Test fun switchThreadWhileTalkingAndIgnoreStaleResults() {
        val root = start().content()
        withCatalog(api)
        val call = DemoPeer().newCall(api)
        Talk.call = call
        call.start()
        until { call.listening }
        val release = java.util.concurrent.CountDownLatch(1)
        val fetching = java.util.concurrent.CountDownLatch(1)
        api.listPage = { project, _, _ ->
            if (project == "personal") {
                fetching.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                JobPage(listOf(api.jobs.first()), null, 1)
            } else JobPage(listOf(api.jobs[1].copy(title = "Frischer Treffer")), null, 1)
        }
        root.press("Projekt und Thread wählen")
        val panel = ShadowDialog.getLatestDialog().content()
        panel.press("Offene Threads")
        assertTrue(fetching.await(5, java.util.concurrent.TimeUnit.SECONDS))
        panel.press("Webshop")
        until { panel.hasText("Frischer Treffer") }
        release.countDown()
        advance(200)
        assertFalse(panel.hasText(api.jobs.first().title))
        panel.press("Frischer Treffer")
        assertTrue(Talk.call === call)
        assertEquals("two", Talk.current.threadId)
        assertTrue(call.listening)
        assertTrue(api.mainThreads.isEmpty())
    }

    @Test fun reuseAnExistingThreadThenStartFreshWithoutChangingTheOldOne() {
        val root = start().content()
        withCatalog(api)
        fun panel() = ShadowDialog.getLatestDialog().content()
        root.press("Aufträge und Verlauf")
        until { panel().hasText(api.jobs.first().title) }
        panel().press(api.jobs.first().title)
        until { panel().hasText("Als Hauptthread verwenden") }
        panel().press("Als Hauptthread verwenden")
        assertTrue(api.mainThreads.isEmpty())
        panel().press("Als Hauptthread festlegen")
        until { Talk.projectId == "talk" && Talk.mainId == "one" }
        assertTrue(root.hasText("Hauptthread fortsetzen"))
        assertEquals("one", api.mainThreads["talk"])
        root.elements().filterIsInstance<TextView>().last { it.text.toString() == "Purple Prompt" }.let {
            var v: View = it
            while (!v.isClickable) v = v.parent as View
            v.performClick()
        }
        panel().press("Offene Threads")
        panel().press("Hauptthread")
        root.capture("history", ShadowDialog.getLatestDialog())
        panel().press("Neuen Hauptthread beginnen")
        assertEquals("one", api.mainThreads["talk"])
        panel().press("Neu beginnen")
        until { Talk.mainId == null }
        assertNull(api.mainThreads["talk"])
        assertTrue(api.jobs.any { it.id == "one" })
        Talk.chooseProject("free")
        assertTrue(root.hasText("Freies Gespräch mit GPT-Live"))
        assertTrue(Talk.free)
    }

    @Test fun chooseDefaultIndependentlyOfTemporaryProjectAndWhileTalking() {
        val a = start()
        val root = a.content()
        withCatalog(api)
        fun panel() = ShadowDialog.getLatestDialog().content()
        root.elements().single { it.contentDescription == "Einstellungen" }.performClick()
        panel().press("Standardprojekt")
        root.capture("default", ShadowDialog.getLatestDialog())
        panel().press("Webshop")
        assertEquals("shop", Talk.projectId)
        assertEquals("shop", a.getSharedPreferences("talk", 0).getString("defaultProject", null))
        assertEquals("shop", Talk.startProject)
        Talk.chooseProject("talk")
        assertEquals("talk", Talk.current.projectId)
        assertEquals("shop", Talk.startProject)
        Talk.chooseProject("auto")
        assertEquals("shop", Talk.current.fallbackProjectId)
        Talk.chooseProject("talk")
        Talk.call = DemoPeer().newCall(api)
        Talk.chooseDefault("personal")
        assertEquals("talk", Talk.projectId)
        assertEquals("personal", Talk.startProject)
        Talk.call?.close()
        Talk.call = null
        Talk.returnToDefault()
        assertEquals("personal", Talk.projectId)
        Talk.chooseDefault("free")
        assertFalse(Talk.projectConversation)
        Talk.chooseProject("shop")
        assertTrue(Talk.projectConversation)
        Talk.returnToDefault()
        assertTrue(Talk.free)
        Talk.chooseDefault(null)
        assertEquals("personal", Talk.projectId)
        assertFalse(a.getSharedPreferences("talk", 0).contains("defaultProject"))
    }

    @Test fun automaticProjectAndChosenFallbackSurviveReloadWithoutRedirectingAnOngoingCall() {
        val a = start()
        val root = a.content()
        withCatalog(api)
        fun panel() = ShadowDialog.getLatestDialog().content()
        root.elements().single { it.contentDescription == "Einstellungen" }.performClick()
        panel().press("Standardprojekt")
        // CompoundButton notifies OnCheckedChangeListener independently of OnClickListener.
        panel().text("Projektnamen erkennen").performClick()
        advance(40)
        assertTrue(Talk.autoRoute)
        panel().press("Webshop")
        assertTrue(panel().hasText("Automatisch · sonst Webshop"))
        assertEquals("auto", Talk.projectId)
        assertEquals("shop", Talk.current.fallbackProjectId)
        panel().press("Standardprojekt")
        root.capture("automatic", ShadowDialog.getLatestDialog())
        Talk.projectId = ""
        Talk.refresh()
        until { !Talk.loading }
        assertTrue(Talk.autoRoute)
        assertEquals("auto", Talk.projectId)
        assertEquals("shop", Talk.current.fallbackProjectId)
        Talk.call = DemoPeer().newCall(api)
        Talk.chooseDefault("talk")
        assertEquals("shop", Talk.current.fallbackProjectId)
        Talk.call?.close()
        Talk.call = null
        Talk.returnToDefault()
        assertEquals("talk", Talk.current.fallbackProjectId)
        Talk.chooseDefault("free")
        assertFalse(Talk.autoRoute)
        assertTrue(Talk.free)
        Talk.chooseProject("auto")
        assertEquals("personal", Talk.fallbackProject)
    }

    @Test fun migratePinnedProjectAndHandleRemovedProjectOnLaunch() {
        val a = start()
        withCatalog(api)
        val prefs = a.getSharedPreferences("talk", 0)
        fun bootWithLegacyChoice(id: String) {
            prefs.edit().clear().putString("project", id).apply()
            Talk.projectId = ""
            Talk.refresh()
            until { !Talk.loading }
        }
        bootWithLegacyChoice("shop")
        assertEquals("shop", Talk.projectId)
        bootWithLegacyChoice("auto")
        assertEquals("auto", Talk.projectId)
        assertEquals("personal", Talk.fallbackProject)
        bootWithLegacyChoice("deleted")
        assertEquals("personal", Talk.projectId)
        Talk.chooseDefault("talk")
        assertFalse(prefs.contains("project"))
    }

    @Test @Config(qualifiers = "en-rUS-w412dp-h892dp-xxhdpi")
    fun recordEnglishDemo() = recordConversationDemo()

    @Test fun recordConversationDemo() {
        org.junit.Assume.assumeTrue(System.getenv("TALK_DEMO") == "1")
        val activity = start()
        withCatalog(api)
        Talk.projectId = "talk"
        val call = DemoPeer().newCall(api)
        Talk.call = call
        call.route = "Lautsprecher"
        call.start()
        until { call.listening }
        Talk.notifyUi()
        val job = api.jobs.first()
        recordDemo(activity, activity.content(), call, if (!activity.english) job else job.copy(
            title = "Check the Android build",
            activity = listOf(ActivityLine("Running tests.", "", "assistant_message"))))
    }

    @Test fun renderedThreadAndContinuation() {
        val a = start()
        withCatalog(api)
        val root = a.content()
        val body = """
            ## Am Donnerstag

            Du hast **zwei Termine**. Zwischen den beiden bleibt *eine Stunde* für die Vorbereitung.

            | Uhrzeit | Termin | Dauer |
            | :--- | :--- | ---: |
            | 09:00 | Projektstart | 30 min |
            | 10:30 | Teamrunde | 45 min |

            ### Vorbereitung

            - [x] Protokoll lesen
            - [ ] [Agenda öffnen](https://example.org/agenda)

            > Die Teamrunde findet heute in Raum **Birke** statt.
        """.trimIndent()
        val stamp = "2026-03-16T08:43:00Z"
        val example = "```json\n[\n  { \"start\": \"09:00\", \"min\": 30 },"
        api.result = api.jobs[2].copy(title = "Kalender für Donnerstag", history = true, answer = body,
            activity = listOf(ActivityLine("**Kalender** gelesen", stamp, "assistant_message")))
        api.readPage = { _, before, item, offset -> when {
            item != null -> {
                check(item == "a" && offset == example.length)
                Dialogue(listOf(Message("a", "\n  { \"start\": \"10:30\", \"min\": 45 }\n]\n```\n\nZusammen sind das **75 Minuten**.", false, stamp, null)))
            }
            before == 20 -> Dialogue(listOf(
                Message("x", "Welcher Raum ist für die Teamrunde gebucht?", true, stamp, null),
                Message("y", "Die Teamrunde ist in **Raum Birke**, direkt neben der Küche.", false, stamp, null),
            ))
            else -> Dialogue(listOf(
                Message("u", "Zeig mir die Startzeiten und Dauer als JSON.", true, stamp, null),
                Message("a", example, false, stamp, example.length),
            ), 20)
        } }
        Jobs(a).detail(api.result!!)
        val dialog = ShadowDialog.getLatestDialog()
        val content = dialog.content()
        until { content.hasText("Am Donnerstag") }
        assertTrue(content.hasText("Teamrunde"))
        assertTrue(content.hasText("Kalender gelesen"))
        assertTrue(content.hasText("Agenda öffnen"))
        assertFalse(content.hasText(body))
        root.capture("markdown", dialog)
        content.press("Verlauf")
        until { content.hasText("Zeig mir die Startzeiten und Dauer als JSON.") }
        content.press("Weiterlesen")
        until { content.hasText("Zusammen sind das 75 Minuten.") }
        content.press("Ältere Nachrichten")
        until { content.hasText("Welcher Raum ist für die Teamrunde gebucht?") }
        root.capture("dialogue", dialog)
        content.press("Antwort")
        content.press("Antwort kopieren")
        val clip = a.getSystemService(android.content.ClipboardManager::class.java).primaryClip
        assertEquals(body, clip?.getItemAt(0)?.text?.toString())
    }

    @Test @Config(qualifiers = "en-rUS-w412dp-h892dp-xxhdpi")
    fun englishConnectionAndThreadPicker() {
        val root = start().content()
        assertTrue(root.hasText("Built specifically for T3 Code · Unofficial"))
        root.press("Set up Purple Prompt")
        val welcome = ShadowDialog.getLatestDialog()
        assertTrue(welcome.content().hasText("1. Connect to T3 Code"))
        assertTrue(welcome.content().hasText("Paste"))
        assertTrue(welcome.content().hasText("Connect to T3"))
        assertTrue(welcome.content().hasText("2. Add OpenAI API key"))
        assertTrue(welcome.content().hasText("Paste pairing link"))
        val options = welcome.content().elements().filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertTrue(options.indexOf("Connect to T3") < options.indexOf("2. Add OpenAI API key"))
        assertTrue(options.indexOf("2. Add OpenAI API key") < options.indexOf("Paste pairing link"))
        assertFalse(welcome.content().hasText("Optional · GPT-Live"))
        root.capture("connect-en", welcome)
        welcome.dismiss()
        api.mainThreads["personal"] = "three"
        withCatalog(api)
        val titles = listOf("Check the Android build", "Fix sign-in on mobile", "Tomorrow’s calendar", "Draft release notes")
        val sample = api.jobs.mapIndexed { i, j ->
            j.copy(title = titles[i], project = if (j.projectId == "shop") "Store" else j.project)
        }
        api.listPage = { _, _, _ -> JobPage(sample, null, 2) }
        Talk.catalog = api.catalog().copy(projects = api.catalog().projects.map {
            it.copy(title = when (it.id) {
                "shop" -> "Store"
                "infra" -> "Infrastructure"
                "docs" -> "Docs"
                else -> it.title
            })
        })
        Talk.jobs = emptyList()
        Talk.notifyUi()
        root.press("Choose project and thread")
        val picker = ShadowDialog.getLatestDialog()
        picker.content().press("Open threads")
        picker.content().press("All projects")
        until { picker.content().hasText(titles[0]) }
        assertTrue(picker.content().elements().filterIsInstance<TextView>().any { it.text.contains("Main thread") })
        assertFalse(picker.content().elements().filterIsInstance<TextView>().any { it.text.contains("Läuft") })
        root.capture("open-threads-en", picker)
        picker.content().press(titles[1])
        assertEquals("two", Talk.current.threadId)
        assertEquals("three", Talk.mainId)
        assertNull(Talk.call)
        assertTrue(api.submitted.isEmpty())
    }

    @Test @Config(qualifiers = "en-rUS-w412dp-h892dp-xxhdpi")
    fun englishOverview() {
        val a = start()
        val root = a.content()
        withCatalog(api)
        val call = DemoPeer().newCall(api)
        Talk.call = call
        call.route = "Speaker"
        call.start()
        until { call.listening }
        advance(42000)
        val sample = listOf(
            api.jobs[2].copy(title = "Tomorrow’s calendar"),
            api.jobs[0].copy(title = "Check the Android build", activity = listOf(
                ActivityLine("Running tests. I’ll check the signed build next.", "", "assistant_message"))),
        )
        for (job in sample) {
            val receipt = Dispatch(job.id, job.runId, "Accepted", true, job.projectId, title = job.title)
            val key = call.jobs.accepted(receipt, job.title, Selection(job.projectId, null))
            call.jobs.observed(key, job)
        }
        Talk.notifyUi()
        advance(250)
        assertTrue(root.hasText("Listening"))
        assertTrue(root.hasText("1 running · 1 done"))
        root.capture("talk-en")
        val frame = android.widget.FrameLayout(a)
        frame.addView(DemoRoute(a), ViewGroup.LayoutParams(WIDE, WIDE))
        frame.addView(CompactBar(a, { _, _ -> }, {}), android.widget.FrameLayout.LayoutParams(a.barWidth(), WRAP,
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply { bottomMargin = a.dp(92) })
        frame.capture("compact-en")
        root.press("1 running · 1 done")
        val panel = ShadowDialog.getLatestDialog()
        assertTrue(panel.content().hasText("Running"))
        assertTrue(panel.content().hasText("Completed"))
        root.capture("jobs-en", panel)
    }

    @Test fun portraitHomeAndActivity() {
        val a = start()
        val root = a.content()
        assertEquals("Purple Prompt", a.getString(R.string.app_name))
        assertTrue(root.hasText("Purple Prompt"))
        root.capture("welcome")
        withCatalog(api)
        assertNotNull(root.text("Bereit"))
        root.capture("ready")
        assertNotNull(root.text("Personal Assistant"))
        val peer = DemoPeer()
        val call = peer.newCall(api)
        Talk.call = call
        call.route = "Lautsprecher"
        call.start()
        until { call.listening }
        advance(42000)
        assertTrue(peer.mic)
        assertNotNull(root.text("Ich höre zu"))
        assertNotNull(root.text("Noch keine Aufträge"))
        api.jobs.filter { it.id != "two" && it.id != "four" }.forEach { job ->
            val start = Dispatch(job.id, job.runId, "Gestartet", true, job.projectId)
            val key = call.jobs.accepted(start, job.title, Selection(job.projectId, null))
            call.jobs.observed(key, job)
        }
        Talk.notifyUi()
        assertNotNull(root.text("1 läuft · 1 fertig"))
        root.capture("talk")
        assertNotNull(root.text("Die Tests laufen"))
        assertNotNull(root.text("Build für Android prüfen"))
        call.toggleMute()
        assertFalse(peer.mic)
        assertNotNull(root.text("Stummgeschaltet"))
        call.toggleMute()
        root.press("Personal Assistant")
        var dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog.content().text("Automatisch"))
        root.capture("projects", dialog)
        dialog.content().press("Automatisch")
        assertEquals("auto", Talk.projectId)
        root.press("1 läuft · 1 fertig")
        dialog = ShadowDialog.getLatestDialog()
        until { dialog.content().hasText(api.jobs.first().title) }
        root.capture("jobs", dialog)
        dialog.content().press(api.jobs.first().title)
        dialog = ShadowDialog.getLatestDialog()
        until { dialog.content().hasText("Aktivität") }
        root.capture("details", dialog)
        dialog.dismiss()
        root.elements().first { it.contentDescription == "Einstellungen" }.performClick()
        dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog.content().text("Digitaler Assistent"))
        root.capture("settings", dialog)
        dialog.content().press("Stimme & Gespräch")
        dialog = ShadowDialog.getLatestDialog()
        until { dialog.content().hasText("Sonna") }
        assertTrue(dialog.content().hasText("GPT-Live 1.2 · ChatGPT-Abo"))
        root.capture("speech", dialog)
        dialog.content().press("Antwortbeginn")
        dialog = ShadowDialog.getLatestDialog()
        root.capture("reply-timing", dialog)
        dialog.content().press("Länger warten")
        assertEquals("low", Talk.speech.eagerness)
        dialog = ShadowDialog.getLatestDialog()
        dialog.content().press("Beim Zuhören")
        dialog = ShadowDialog.getLatestDialog()
        root.capture("reactions", dialog)
        dialog.content().press("Gesprächig")
        assertEquals("lively", Talk.speech.reactions)
        ShadowDialog.getLatestDialog().dismiss()
        val frame = android.widget.FrameLayout(a)
        frame.addView(DemoRoute(a), ViewGroup.LayoutParams(WIDE, WIDE))
        val bar = CompactBar(a, { _, _ -> }, {})
        frame.addView(bar, android.widget.FrameLayout.LayoutParams(a.barWidth(), WRAP,
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply { bottomMargin = a.dp(92) })
        frame.capture("compact")
    }

    @Test @Config(qualifiers = "de-rDE-w320dp-h568dp-xhdpi")
    fun smallPhone() = compact("small")

    @Test @Config(qualifiers = "de-rDE-w800dp-h360dp-land-xhdpi")
    fun landscapePhone() = compact("landscape")

    private fun compact(name: String) {
        val root = start().content()
        withCatalog(api)
        root.capture(name)
        val button = root.elements().filterIsInstance<ImageView>().single { it.contentDescription == "Gespräch starten" }
        val coords = IntArray(2)
        button.getLocationInWindow(coords)
        assertTrue("Start must fit", button.width >= button.context.dp(48) && coords[1] + button.height <= root.height)
        assertTrue("Orbit must stay visible", root.elements().filterIsInstance<Orbit>().first().height > 0)
        val call = DemoPeer().newCall(api)
        Talk.call = call
        call.start()
        until { call.listening }
        api.jobs.forEach { j ->
            val start = Dispatch(j.id, j.runId, "Gestartet", true, j.projectId)
            val key = call.jobs.accepted(start, j.title, Selection(j.projectId, null))
            call.jobs.observed(key, if (j.id == "one") j.copy(waiting = true, question = "Welchen Build soll ich prüfen?") else j)
        }
        Talk.notifyUi()
        advance(320)
        root.capture("activity-" + name)
        val brand = root.text("Purple Prompt")
        assertTrue("The full app name must fit", brand.layout.lineCount == 1 &&
            brand.layout.getEllipsisCount(0) == 0 && brand.paint.measureText(brand.text.toString()) <= brand.width)
        val prompt = root.text("Rückfrage an dich")
        assertTrue("The whole step must fit", prompt.layout.getEllipsisCount(0) == 0 && prompt.layout.height <= prompt.height)
        assertTrue("Orbit must stay visible during work", root.elements().filterIsInstance<Orbit>().first().height > 0)
        button.getLocationInWindow(coords)
        assertTrue("Hang-up must stay visible", button.height >= button.context.dp(48) && coords[1] + button.height <= root.height)

        screen!!.windowFocusChanged(true)
        Talk.cameraControl("chatgpt", CameraControl.TOUCH, automatic = true)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        root.press("Frontkamera einschalten")
        advance(850)
        assertTrue(call.camera.sending)
        until { call.camera.checks.status == SceneStatus.CURRENT }
        root.capture("camera-" + name)
        root.press("Kamera wechseln")
        until { call.camera.checks.status == SceneStatus.CURRENT }
        advance(850)
        root.press("Kameralicht einschalten")
        root.capture("camera-light-" + name)
        val badge = root.elements().single { it.contentDescription == "Rückkamera · Live" } as TextView
        assertEquals(0, badge.layout.getEllipsisCount(0))
        val label = android.graphics.Rect()
        val lamp = android.graphics.Rect()
        assertTrue((badge.parent as View).getGlobalVisibleRect(label))
        assertTrue(root.elements().single { it.contentDescription == "Kameralicht ausschalten" }.getGlobalVisibleRect(lamp))
        assertTrue("The light may not cover the live status", label.right < lamp.left)
        root.press("Bild geprüft")
        root.capture("camera-options-" + name)
        val mic = root.elements().single { it.contentDescription == "Stummschalten" }
        val video = root.elements().single { it.contentDescription == "Kamera aus" }
        assertEquals(mic.top + mic.height / 2, video.top + video.height / 2)
        for (control in listOf(video, mic, root.text("Bild prüfen"), root.text("Ansagen"),
                root.elements().single { it.contentDescription == "Kameralicht ausschalten" },
                root.elements().single { it.contentDescription == "Kamera wechseln" })) {
            val rect = android.graphics.Rect()
            if (control is TextView) assertEquals(0, control.layout.getEllipsisCount(0))
            assertTrue(control.isShown && control.getGlobalVisibleRect(rect))
            assertTrue(rect.width() >= root.context.dp(48) && rect.height() >= root.context.dp(48))
            assertTrue(rect.left >= 0 && rect.right <= root.width && rect.bottom <= root.height)
        }
        root.press("Optionen schließen")
        root.press("Kamera wechseln")
        assertFalse(call.camera.hasTorch || call.camera.lightOn)
        assertTrue(call.listening)
    }

    private fun MainActivity.content() = findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
    private fun Dialog.content() = findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
    private fun View.elements(): Sequence<View> = sequence {
        yield(this@elements)
        if (this@elements is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).elements())
    }
    private fun View.hasText(value: String) = elements().any { it is TextView && it.text.toString() == value }
    private fun View.text(value: String) = elements().filterIsInstance<TextView>().first { it.text.toString() == value }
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
