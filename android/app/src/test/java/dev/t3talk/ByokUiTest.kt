package dev.t3talk

import android.app.Application
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import dev.t3talk.costs.CostPolicy
import dev.t3talk.costs.CostRecord
import dev.t3talk.costs.LimitAction
import dev.t3talk.costs.showCostPanel
import dev.t3talk.live.ActivatablePeer
import dev.t3talk.live.InstantConfig
import dev.t3talk.live.InstantTicket
import dev.t3talk.live.OpenAiLiveClient
import dev.t3talk.live.PreparedCall
import dev.t3talk.security.DeviceCredentials
import dev.t3talk.security.DeviceStore
import dev.t3talk.security.OpenAiKeyStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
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
    private var savedKeyStore: OpenAiKeyStore? = null

    private fun memoryKeyStore(): OpenAiKeyStore {
        val storage = object : DeviceStore.KeyValueStorage {
            var value: String? = null
            override fun readEnvelope(): DeviceStore.StorageRead =
                value?.let { DeviceStore.StorageRead.Present(it) } ?: DeviceStore.StorageRead.Empty
            override fun writeEnvelope(envelope: String): Boolean { value = envelope; return true }
            override fun clear(): Boolean { value = null; return true }
        }
        val box = object : DeviceStore.SecretBox {
            private var key: SecretKey? = null
            private val rng = SecureRandom()
            private fun ensureKey(): SecretKey = key ?: KeyGenerator.getInstance("AES").run {
                init(256, rng); generateKey().also { key = it }
            }
            override fun encrypt(plaintext: ByteArray, aad: ByteArray): DeviceStore.EncryptedBlob {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                val iv = ByteArray(12).also(rng::nextBytes)
                cipher.init(Cipher.ENCRYPT_MODE, ensureKey(), GCMParameterSpec(128, iv))
                cipher.updateAAD(aad)
                return DeviceStore.EncryptedBlob(iv, cipher.doFinal(plaintext))
            }
            override fun decrypt(blob: DeviceStore.EncryptedBlob, aad: ByteArray): ByteArray? {
                val k = key ?: return null
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob.iv))
                cipher.updateAAD(aad)
                return cipher.doFinal(blob.ciphertextWithTag)
            }
            override fun destroyKey() { key = null }
        }
        return OpenAiKeyStore(storage, box, OpenAiKeyStore.buildAadForScope("dev.t3talk.test"))
    }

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
        Talk.pendingSetupContinue = false
        Talk.costs.clearHistory()
        Talk.voiceName = null
        Talk.api = null
        Talk.catalog = null
        if (Talk.hasOpenAiKey) Talk.clearOpenAiKey()
        Talk.openAiClient = OpenAiLiveClient()
        savedKeyStore?.let {
            Talk.keyStore = it
            savedKeyStore = null
        }
        screen?.pause()?.stop()?.destroy()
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
        assertTrue(view.hasText("1. Mit T3 Code verbinden"))
        val mcpInput = view.elements().filterIsInstance<EditText>().firstOrNull { it.hint?.toString() == "https://…/mcp" }
        assertNotNull(mcpInput)
        assertTrue(view.hasText("Einfügen"))
        assertTrue(view.hasText("Mit T3 verbinden"))
        assertTrue(view.hasText("2. OpenAI API-Schlüssel hinterlegen"))
        assertTrue(view.hasText("Sprachdienst (optional · Testphase)"))
        root.capture("setup-api", panel)

        // Direct typing into the field must work without touching the clipboard.
        mcpInput!!.setText("https://t3.example.org/mcp")
        view.press("Mit T3 verbinden")
        val confirm = ShadowDialog.getLatestDialog()
        assertTrue(confirm.content().hasText("Bei T3 anmelden"))
        assertTrue(confirm.content().hasText("https://t3.example.org/mcp"))
        confirm.dismiss()
    }

    @Test @Config(qualifiers = "de-rDE-w320dp-h568dp-xhdpi")
    fun onboardingInputRowFitsNarrowPhone() {
        val activity = start()
        val root = activity.content()
        root.press("Purple Prompt einrichten")
        val panel = ShadowDialog.getLatestDialog()
        val view = panel.content()
        val w = activity.resources.displayMetrics.widthPixels
        val h = activity.resources.displayMetrics.heightPixels
        view.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((h * .85).toInt(), View.MeasureSpec.AT_MOST),
        )
        view.layout(0, 0, w, view.measuredHeight)
        val paste = view.elements().filterIsInstance<TextView>().first { it.text.toString() == "Einfügen" }
        val connect = view.elements().filterIsInstance<TextView>().first { it.text.toString() == "Mit T3 verbinden" }
        assertTrue("Paste button must have positive width", paste.width > 0)
        assertTrue("Connect button must have positive width", connect.width > 0)
        val pasteRect = android.graphics.Rect()
        val connectRect = android.graphics.Rect()
        assertTrue(paste.getGlobalVisibleRect(pasteRect))
        assertTrue(connect.getGlobalVisibleRect(connectRect))
        assertTrue(pasteRect.left >= 0 && pasteRect.right <= connectRect.left && connectRect.right <= view.width)
    }

    @Test fun returnsToSetupStep2AfterDirectT3LoginWithoutApiKey() {
        val activity = start()
        val demoApi = DemoApi(subscription = false)
        Talk.api = demoApi
        Talk.catalog = demoApi.catalog().copy(
            mode = "android",
            voices = listOf("android"),
            liveModels = emptyList(),
            liveVideo = false,
            frameCheck = false,
            mainThreads = emptyMap(),
        )
        Talk.projectId = Talk.catalog!!.defaultProject
        Talk.pendingSetupContinue = true
        Talk.notifyUi()
        advance(50)

        assertFalse(Talk.pendingSetupContinue)
        val panel = ShadowDialog.getLatestDialog()
        assertTrue(panel.isShowing)
        val view = panel.content()
        assertTrue(view.hasText("1. T3 Code verbunden"))
        assertTrue(view.hasText("2. OpenAI API-Schlüssel hinterlegen"))
        assertTrue(view.hasText("Ohne Schlüssel fortfahren (Android-Stimme)"))
        assertFalse(view.hasText("Sprachdienst (optional · Testphase)"))
        activity.content().capture("setup-step2", panel)

        view.press("Ohne Schlüssel fortfahren (Android-Stimme)")
        assertFalse(panel.isShowing)
        Talk.notifyUi()
        advance(50)
        assertFalse(ShadowDialog.getLatestDialog().isShowing)
    }

    @Test fun savingOpenAiKeyImmediatelyEnablesGptLiveAndCameraButton() {
        val activity = start()
        savedKeyStore = Talk.keyStore
        Talk.keyStore = memoryKeyStore()
        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"id":"gpt-live-1.2"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        Talk.openAiClient = OpenAiLiveClient("https://api.openai.test", fakeHttp)
        val demoApi = DemoApi(subscription = false)
        Talk.api = demoApi
        Talk.catalog = demoApi.catalog().copy(
            mode = "android",
            voices = listOf("android"),
            liveModels = emptyList(),
            liveVideo = false,
            frameCheck = false,
            mainThreads = emptyMap(),
        )
        Talk.projectId = Talk.catalog!!.defaultProject
        Talk.notifyUi()
        advance(50)
        assertTrue(Talk.androidVoice)
        assertFalse(Talk.catalog!!.liveVideo)

        var done = false
        var savedOk = false
        Talk.setOpenAiKey("sk-proj-fake1234567890123456") { result ->
            savedOk = result.isSuccess
            assertEquals("api", Talk.catalog?.mode)
            assertTrue(Talk.catalog?.liveVideo == true)
            assertFalse(Talk.androidVoice)
            assertEquals(LIVE_12, Talk.speech.model)
            done = true
        }
        until { done }
        assertTrue(savedOk)
        assertEquals("api", Talk.catalog?.mode)
        assertTrue(Talk.catalog?.liveVideo == true)
        assertFalse(Talk.androidVoice)

        val peer = DemoPeer()
        val call = peer.newCall(demoApi)
        Talk.call = call
        call.start()
        until { call.listening }
        Talk.notifyUi()
        advance(50)
        val cameraButton = activity.content().elements().firstOrNull { it.contentDescription == "Frontkamera einschalten" }
        assertNotNull(cameraButton)
        assertEquals(View.VISIBLE, cameraButton!!.visibility)
    }

    @Test fun homeShowsActionableBannerWhenDirectModeLacksOpenAiKey() {
        val activity = start()
        val demoApi = DemoApi(subscription = false)
        Talk.api = demoApi
        Talk.catalog = demoApi.catalog().copy(
            mode = "android",
            voices = listOf("android"),
            liveModels = emptyList(),
            liveVideo = false,
            frameCheck = false,
            mainThreads = emptyMap(),
        )
        Talk.projectId = Talk.catalog!!.defaultProject
        Talk.notifyUi()
        advance(50)

        val root = activity.content()
        val banner = root.elements().firstOrNull {
            it.contentDescription == "OpenAI API-Schlüssel für GPT-Live und Kamera einrichten"
        }
        assertNotNull(banner)
        assertEquals(View.VISIBLE, banner!!.visibility)
        assertTrue(root.hasText("Android-Stimme · Key für GPT-Live & Kamera"))
        assertTrue(root.hasText("Einrichten"))
        root.capture("home-needs-key")

        assertTrue(banner.performClick())
        advance(50)
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog.isShowing)
        assertTrue(dialog.content().hasText("OpenAI API-Schlüssel"))
        dialog.dismiss()
    }

    @Test fun instantConnectCallShowsCameraButtonWhenVideoEnabled() {
        val activity = start()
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

        val fakePeer = object : VoicePeer, ActivatablePeer {
            override val video = DemoCamera()
            private var listener: VoiceListener? = null
            override fun prepareOffer(videoRequested: Boolean, dcid: Int?, onOffer: (String) -> Unit, onError: (String) -> Unit) = Unit
            override fun activate(listener: VoiceListener, answerSdp: String) {
                this.listener = listener
                listener.network(true)
                listener.event("""{"type":"session.started","session":{"model":"gpt-live-1.2"}}""")
            }
            override fun discard() = Unit
            override fun connect() = Unit
            override fun answer(sdp: String) = Unit
            override fun send(text: String) = Unit
            override fun microphone(enabled: Boolean) = Unit
            override fun shutdown(closeFrame: String?, onFinalEvent: ((String) -> Unit)?) = Unit
        }
        val prepared = PreparedCall(
            peer = fakePeer,
            ticket = InstantTicket("t1", 9_999_999_999L, "sample-answer"),
            config = InstantConfig("fp", "nuri", false, LIVE_12, "{}", true, null, 4),
        )
        val call = LiveCall(demoApi, "nuri", { error("Should reuse prepared peer") }, {}, {}, preparedCall = prepared)
        Talk.call = call
        call.start()
        until { call.listening }
        Talk.notifyUi()
        advance(50)

        val cameraButton = activity.content().elements().firstOrNull { it.contentDescription == "Frontkamera einschalten" }
        assertNotNull(cameraButton)
        assertEquals(View.VISIBLE, cameraButton!!.visibility)
    }

    @Test fun backgroundNotifyAndActiveInstantCallShowAllControlsAndFullCostPill() {
        val activity = start()
        seedDemoCosts()
        configureDemoApiCatalog()
        // Simulate off-main-thread Instant Connect callback: must marshal safely without corrupting layout state.
        val done = java.util.concurrent.CountDownLatch(1)
        Thread {
            Talk.notifyUi()
            done.countDown()
        }.start()
        assertTrue(done.await(3, java.util.concurrent.TimeUnit.SECONDS))
        advance(100)

        val fakePeer = object : VoicePeer, ActivatablePeer {
            override val video = DemoCamera()
            override fun prepareOffer(videoRequested: Boolean, dcid: Int?, onOffer: (String) -> Unit, onError: (String) -> Unit) = Unit
            override fun activate(listener: VoiceListener, answerSdp: String) {
                listener.network(true)
                listener.event("""{"type":"session.started","session":{"model":"gpt-live-1.2"}}""")
            }
            override fun discard() = Unit
            override fun connect() = Unit
            override fun answer(sdp: String) = Unit
            override fun send(text: String) = Unit
            override fun microphone(enabled: Boolean) = Unit
            override fun shutdown(closeFrame: String?, onFinalEvent: ((String) -> Unit)?) = Unit
        }
        val prepared = PreparedCall(
            peer = fakePeer,
            ticket = InstantTicket("t1", 9_999_999_999L, "sample-answer"),
            config = InstantConfig("fp", "nuri", false, LIVE_12, "{}", true, null, 4),
        )
        val demoApi = DemoApi(subscription = false)
        val call = LiveCall(demoApi, "nuri", { error("Should reuse prepared peer") }, {}, {},
            preparedCall = prepared, keyFingerprint = "fp-demo", costTracker = Talk.costs, titleRefiner = null)
        Talk.call = call
        call.start()
        until { call.listening }
        call.jobs.accepted(
            Dispatch("t-1", "r-1", "Gestartet in Personal Assistant.", true, "personal", title = "Rothaus-Webseite", subject = "Rothaus-Webseite aufrufen"),
            "Rothaus-Webseite",
            Talk.current,
        )
        call.event("""{"type":"session.usage.updated","usage":{"seconds":16,"active_seconds":16,"paused_seconds":0}}""")
        advance(100)
        Talk.notifyUi()
        advance(100)

        val root = activity.content()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(root.width.coerceAtLeast(1080), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(root.height.coerceAtLeast(2200), View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        advance(50)

        val cameraButton = root.elements().firstOrNull { it.contentDescription == "Frontkamera einschalten" }
        val compactButton = root.elements().firstOrNull {
            it.contentDescription == "Kompakt anzeigen" && it.parent === cameraButton?.parent
        }
        val topShrink = root.elements().firstOrNull {
            it.contentDescription == "Kompakt anzeigen" && it.parent !== cameraButton?.parent
        }
        assertNotNull(cameraButton)
        assertNotNull(compactButton)
        assertEquals(View.VISIBLE, cameraButton!!.visibility)
        assertEquals(View.VISIBLE, compactButton!!.visibility)
        assertTrue("Camera button must have non-zero width", cameraButton.width > 0)
        assertTrue("Compact button must have non-zero width", compactButton.width > 0)
        assertEquals(View.GONE, topShrink?.visibility)

        val costView = root.elements().filterIsInstance<TextView>().firstOrNull {
            it.text.toString().startsWith("Laufend ~")
        }
        assertNotNull("Expected live cost text", costView)
        assertTrue("Cost text must not be ellipsized: '${costView!!.text}'",
            costView.layout == null || costView.layout.getEllipsisCount(0) == 0)
        root.capture("active-call-rc4")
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
