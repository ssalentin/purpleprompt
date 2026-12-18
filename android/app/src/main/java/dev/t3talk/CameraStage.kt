package dev.t3talk

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

internal const val REQUEST_CAMERA = 12

/** The only screen that can authorize and display an outgoing camera. */
internal class CameraStage(private val activity: MainActivity, private val orbit: Orbit) :
    FrameLayout(activity), CameraHost {
    private val flip: View
    private val badge: TextView
    private val describe: TextView
    private val observe: TextView
    private val card = FrameLayout(activity)
    private val viewport = FrameLayout(activity)
    private var preview: CameraPreview? = null
    private var current: LiveCamera? = null
    private var consent: Panel? = null
    private data class Grant(val camera: LiveCamera, val expires: Long, val allow: () -> Unit)
    private var grant: Grant? = null
    private var waiting = false
    override val visible get() = activity.cameraVisible && isShown &&
        !activity.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    init {
        with(activity) {
            addView(orbit, LayoutParams(WIDE, WIDE))
            card.background = rounded(quiet, 26)
            card.clipToOutline = true
            card.visibility = GONE
            addView(card, LayoutParams(WIDE, WIDE).apply { setMargins(0, dp(12), 0, dp(16)) })
            card.addView(viewport, LayoutParams(WIDE, WIDE))
            val shade = 0xe5130f1d.toInt()
            val live = line().apply {
                pad(13, 0)
                background = rounded(shade, 22)
                add(View(activity).apply { background = rounded(pink, 8) }, 8, 8, end = 7)
            }
            badge = live.add(label("", 13, light, true).single(), WRAP)
            badge.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            card.addView(live, LayoutParams(WRAP, dp(36), Gravity.TOP or Gravity.START).apply {
                topMargin = dp(18); marginStart = dp(14)
            })
            flip = circle(R.drawable.flip_camera, ui("Kamera wechseln", "Switch camera"), 24, 48, light, shade) {
                current?.command(CameraCommand.FLIP, voice = false)
            }
            card.addView(flip, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(12); marginEnd = dp(12)
            })
            val tools = line().apply { gravity = Gravity.CENTER }
            fun action(onTap: () -> Unit) = label("", 13, light, true).single().apply {
                background = press(shade, 28)
                pad(13, 0)
                maxWidth = dp((resources.configuration.screenWidthDp / 2 - 32).coerceIn(100, 175))
                gravity = Gravity.CENTER
                isFocusable = true
                setOnClickListener { onTap() }
            }
            describe = tools.add(action { current?.command(CameraCommand.DESCRIBE, voice = false) }, WRAP, 48, end = 8)
            observe = tools.add(action {
                val camera = current ?: return@action
                camera.command(if (camera.checks.watching) CameraCommand.END_WATCH else CameraCommand.WATCH, voice = false)
            }, WRAP, 48)
            card.addView(tools, LayoutParams(WIDE, WRAP, Gravity.BOTTOM).apply {
                bottomMargin = dp(14)
            })
        }
    }

    fun render(camera: LiveCamera?) {
        if (current !== camera) {
            detach()
            current = camera
            camera?.host = this
        }
        orbit.visibility = if (camera?.active == true) INVISIBLE else VISIBLE
        if (camera == null) return
        with(activity) {
            flip.visibility = if (camera.lenses.size > 1) VISIBLE else GONE
            badge.text = when {
                !camera.sending -> ui("Kamera startet …", "Starting camera…")
                camera.lens == Lens.BACK -> ui("Rückkamera · Live", "Rear camera · Live")
                else -> ui("Frontkamera · Live", "Front camera · Live")
            }
            val checks = camera.checks
            describe.visibility = if (checks.canDescribe && camera.sending && !checks.watching) VISIBLE else GONE
            describe.isEnabled = !checks.inspecting
            describe.text = if (checks.inspecting) ui("Prüfe Bild …", "Checking…") else ui("Bild prüfen", "Check image")
            observe.visibility = if (camera.sending && (checks.canDescribe || camera.mode == "api")) VISIBLE else GONE
            observe.isEnabled = !checks.inspecting || checks.watching
            observe.setTextColor(if (checks.watching) pink else light)
            observe.contentDescription = if (checks.watching) ui("Beobachtung aus", "Stop watching") else ui("Szene beobachten", "Watch for changes")
            countdown()
        }
        resumeGrant()
    }

    fun countdown() {
        val checks = current?.checks ?: return
        if (observe.visibility != VISIBLE) return
        val title = if (checks.watching) activity.ui("Stopp", "Stop") + " · ${checks.seconds} s"
            else activity.ui("1 Min. beobachten", "Watch for 1 min")
        if (observe.text != title) observe.text = title
    }

    override fun show(port: CameraPort, lens: Lens): CameraPreview {
        val next = port.preview(activity, lens)
        preview = next
        viewport.addView(next.view, LayoutParams(WIDE, WIDE))
        card.visibility = VISIBLE
        card.keepScreenOn = true
        return next
    }

    override fun hide() {
        card.keepScreenOn = false
        card.visibility = GONE
        viewport.removeAllViews()
        preview?.let { runCatching { it.release() } }
        preview = null
        orbit.visibility = VISIBLE
    }

    fun obscure() {
        if (current?.active == true || grant == null && consent == null) current?.stop()
    }

    fun detach() {
        grant = null
        waiting = false
        consent?.dismiss()
        consent = null
        current?.let {
            if (it.host === this) {
                it.stop(notify = false)
                it.host = null
            }
        }
        current = null
        hide()
    }

    private fun permitted() = activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun authorize(camera: LiveCamera, voice: Boolean, allow: () -> Unit) {
        if (camera !== current || grant != null || consent != null || !visible) return
        val control = Talk.cameraControl(camera.mode)
        if (voice && control == CameraControl.TOUCH) {
            activity.toast(activity.ui("Kamera nur per Taste freigegeben.", "Camera is set to touch only."))
            return
        }
        fun request() {
            if (camera !== current || !camera.available) return
            grant = Grant(camera, SystemClock.elapsedRealtime() + 45000, allow)
            if (permitted()) resumeGrant() else {
                waiting = true
                activity.requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            }
        }
        if (control != CameraControl.ASK) return request()
        consent = activity.cameraChoices(camera.mode, camera.checks.canDescribe, { request() }) { consent = null }
    }

    fun permissionResult() {
        waiting = false
        if (!permitted()) {
            grant = null
            activity.toast(activity.ui("Kamera bleibt aus. Du kannst sie in den App-Berechtigungen freigeben.",
                "Camera stayed off. You can allow access in Android app permissions."))
        } else resumeGrant()
    }

    private fun resumeGrant() {
        val pending = grant ?: return
        if (waiting || !visible) return
        grant = null
        if (current === pending.camera && SystemClock.elapsedRealtime() < pending.expires && permitted()) pending.allow()
    }
}

internal fun MainActivity.cameraChoices(mode: String?, frameCheck: Boolean, start: (() -> Unit)? = null,
                                        dismiss: () -> Unit = {}): Panel {
    val panel = open(ui("Kamera im Gespräch", "Camera in a call"))
    val box = panel.column
    box.add(label(ui("Die Kamera startet immer ausgeschaltet. Wenn du sie einschaltest, geht Livevideo direkt an OpenAI. Stummschalten und Verlassen der Ansicht stoppen die Kamera.",
        "The camera starts off. When you turn it on, live video goes directly to OpenAI. Muting or leaving this screen stops the camera."), 15))
    if (mode == "chatgpt") {
        box.add(label(ui("Live-Bilderkennung über Codex ist experimentell.", "Live vision via Codex is experimental."), 14, soft), top = 10)
        if (frameCheck) box.add(label(ui("„Bild prüfen“ sendet ein Bild über deinen Server an Codex. „Szene beobachten“ sendet für eine Minute bis zu fünf Bilder bei Veränderungen. Beides nutzt dein Abo.",
            "“Check image” sends one frame through your server to Codex. “Watch for changes” sends up to five frames over one minute. Both use your subscription."), 14, soft), top = 8)
    } else box.add(label(ui("Die OpenAI API berechnet bei aktiver Kamera den Videotarif.",
        "The OpenAI API charges the video rate while sharing."), 14, soft), top = 10)
    box.add(label(ui("„Kamera an“ · „Kamera wechseln“ · „Kamera aus“",
        "“Camera on” · “Switch camera” · “Camera off”"), 14, lilac, true), top = 16)
    fun choose(control: CameraControl) {
        Talk.cameraControl(mode, control)
        panel.dismiss()
        start?.invoke()
    }
    box.add(button(ui("Mit Sprache und Taste", "Voice and touch")) { choose(CameraControl.VOICE) }, top = 20)
    box.add(button(ui("Nur per Taste", "Touch only"), false) { choose(CameraControl.TOUCH) }, top = 8)
    panel.setOnDismissListener { dismiss() }
    panel.show()
    return panel
}
