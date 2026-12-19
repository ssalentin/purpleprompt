package dev.t3talk

import android.Manifest
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.drawable.InsetDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView

internal const val REQUEST_CAMERA = 12

/** The only screen that can authorize and display an outgoing camera. */
internal class CameraStage(private val activity: MainActivity, private val orbit: Orbit) :
    FrameLayout(activity), CameraHost {
    private val flip: View
    private val torch: ImageView
    private val scene: TextView
    private val actions: View
    private var expanded = false
    private val shade = 0xe5130f1d.toInt()
    override val automaticChecks get() = Talk.automaticCamera == true
    private val badge: TextView
    private val describe: TextView
    private val observe: TextView
    private val card = FrameLayout(activity)
    private val viewport = FrameLayout(activity)
    private val controls = FrameLayout(activity)
    private val compact = resources.configuration.let {
        it.screenWidthDp < 375 || it.screenHeightDp < 640 || it.fontScale > 1.15f
    }
    private val frame = OrbitFrame(resources.displayMetrics.density,
        activity.dp(if (resources.configuration.screenHeightDp < 640) 18 else 28))
    private val starting = activity.label(activity.ui("Kamera startet …", "Starting camera…"), 13, lilac, true)
    private var transition: ValueAnimator? = null
    private var rendered = false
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
            orbit.frame = frame
            card.visibility = GONE
            addView(card, LayoutParams(WIDE, WIDE).apply {
                setMargins(frame.inset, frame.verticalInset, frame.inset, frame.verticalInset)
            })
            addView(orbit, LayoutParams(WIDE, WIDE))
            starting.visibility = GONE
            addView(starting, LayoutParams(WRAP, WRAP, Gravity.CENTER))
            card.addView(viewport, LayoutParams(WIDE, WIDE))
            card.addView(controls, LayoutParams(WIDE, WIDE))
            val live = line().apply {
                pad(13, 0)
                background = rounded(shade, 22)
                add(View(activity).apply { background = rounded(pink, 8) }, 8, 8, end = 7)
            }
            badge = live.add(label("", 13, light, true).single(), WRAP)
            badge.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            controls.addView(live, LayoutParams(WRAP, dp(if (compact) 30 else 36), Gravity.TOP or Gravity.START).apply {
                topMargin = dp(if (compact) 12 else 18)
                marginStart = dp(14)
                marginEnd = dp(120) // Two 48dp controls and room for the gaps.
            })
            flip = circle(R.drawable.flip_camera, ui("Kamera wechseln", "Switch camera"), 24, 48, light, shade) {
                current?.command(CameraCommand.FLIP, voice = false)
            }
            val switches = line()
            torch = switches.add(circle(R.drawable.torch_off, "", 23, 48, light, shade) {
                val camera = current ?: return@circle
                camera.command(if (camera.lightOn) CameraCommand.LIGHT_OFF else CameraCommand.LIGHT_ON, voice = false)
            }, 48, 48, end = 6)
            switches.add(flip, 48, 48)
            controls.addView(switches, LayoutParams(WRAP, dp(48), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(if (compact) 5 else 12); marginEnd = dp(if (compact) 6 else 12)
            })

            fun action(onTap: () -> Unit) = label("", 13, light, true).single().apply {
                background = InsetDrawable(press(shade, 28), 0, dp(5), 0, dp(5))
                pad(if (compact) 10 else 14, 0)
                gravity = Gravity.CENTER
                isFocusable = true
                setOnClickListener { onTap() }
            }
            fun bottom() = LayoutParams(WRAP, dp(48), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(if (compact) 3 else 14)
            }
            scene = action {
                expanded = true
                render(current)
            }.apply {
                accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
                compoundDrawablePadding = dp(8)
                maxWidth = dp(resources.configuration.screenWidthDp - 64)
            }
            controls.addView(scene, bottom())
            val tools = line().apply { gravity = Gravity.CENTER }
            actions = tools
            fun choose(command: CameraCommand?) {
                expanded = false
                if (command != null) current?.command(command, voice = false)
                render(current)
            }
            describe = tools.add(action { choose(CameraCommand.DESCRIBE) }, WRAP, 48, end = 6)
            describe.text = ui("Bild prüfen", "Check image")
            observe = tools.add(action {
                choose(if (current?.checks?.watching == true) CameraCommand.END_WATCH else CameraCommand.WATCH)
            }, WRAP, 48, end = 6)
            tools.add(circle(R.drawable.close, ui("Optionen schließen", "Close options"), 20, 48, light, shade) {
                choose(null)
            }, 48, 48)
            controls.addView(tools, bottom())
        }
    }

    fun render(camera: LiveCamera?) {
        if (current !== camera) {
            detach()
            current = camera
            camera?.host = this
        }
        if (camera == null) return
        with(activity) {
            flip.visibility = if (camera.lenses.size > 1) VISIBLE else GONE
            val lens = when {
                !camera.sending -> ui("Kamera startet …", "Starting camera…")
                camera.lens == Lens.BACK -> ui("Rückkamera · Live", "Rear camera · Live")
                else -> ui("Frontkamera · Live", "Front camera · Live")
            }
            badge.contentDescription = lens
            badge.text = when {
                !compact -> lens
                !camera.sending -> ui("Start …", "Starting…")
                resources.configuration.fontScale > 1.15f || resources.configuration.screenWidthDp < 350 -> "Live"
                camera.lens == Lens.BACK -> ui("Hinten · Live", "Rear · Live")
                else -> ui("Vorne · Live", "Front · Live")
            }
            torch.visibility = if (camera.hasTorch) VISIBLE else GONE
            torch.isEnabled = !camera.changingLight
            torch.alpha = if (camera.changingLight) .55f else 1f
            torch.contentDescription = if (camera.lightOn) ui("Kameralicht ausschalten", "Turn camera light off")
                else ui("Kameralicht einschalten", "Turn camera light on")
            if (torch.tag != camera.lightOn) {
                torch.tag = camera.lightOn
                torch.setImageResource(if (camera.lightOn) R.drawable.torch else R.drawable.torch_off)
                torch.setColorFilter(if (camera.lightOn) ink else light)
                torch.background = press(if (camera.lightOn) 0xffffdc8c.toInt() else shade, 99)
            }
            val checks = camera.checks
            val showTools = camera.sending && (checks.canDescribe || camera.mode == "api")
            scene.visibility = if (showTools && !expanded) VISIBLE else GONE
            actions.visibility = if (showTools && expanded) VISIBLE else GONE
            describe.visibility = if (checks.canDescribe) VISIBLE else GONE
            describe.isEnabled = !checks.inspecting
            describe.alpha = if (checks.inspecting) .55f else 1f
            observe.text = when {
                checks.watching -> ui("Ansagen aus", "Stop alerts")
                compact -> ui("Ansagen", "Announce")
                else -> ui("Änderungen ansagen", "Announce changes")
            }
            observe.setTextColor(if (checks.watching) pink else light)
            observe.contentDescription = if (checks.watching) ui("Beobachtung aus", "Stop watching") else ui("Szene beobachten", "Watch for changes")
            val title = when (checks.status) {
                SceneStatus.IDLE -> if (checks.watching) ui("Ansagen aktiv", "Alerts on") else ui("Kameraoptionen", "Camera options")
                SceneStatus.CHECKING -> ui("Prüfe Bild …", "Checking view…")
                SceneStatus.CURRENT -> if (checks.watching) ui("Bild geprüft · Ansagen an", "View checked · Alerts on")
                    else ui("Bild geprüft", "View checked")
                SceneStatus.CHANGED -> ui("Neues Motiv", "View changed")
                SceneStatus.MOVING -> ui("Kurz ruhig halten", "Hold still briefly")
                SceneStatus.LIMITED -> ui("Warte auf Bildprüfung", "Waiting to check")
                SceneStatus.UNAVAILABLE -> ui("Kein aktuelles Bild", "No current view")
            }
            if (scene.text != title) {
                scene.text = title
                scene.contentDescription = title + " · " + ui("Optionen", "Options")
                val checked = checks.status == SceneStatus.CURRENT
                val icon = getDrawable(if (checked) R.drawable.check else R.drawable.video)?.mutate()?.apply {
                    setTint(if (checked) green else lilac)
                    setBounds(0, 0, dp(17), dp(17))
                }
                val more = getDrawable(R.drawable.down)?.mutate()?.apply {
                    setTint(soft)
                    setBounds(0, 0, dp(15), dp(15))
                }
                scene.setCompoundDrawablesRelative(icon, null, more, null)
            }
        }
        resumeGrant()
    }

    override fun show(port: CameraPort, lens: Lens): CameraPreview {
        val next = port.preview(activity, lens)
        preview = next
        expanded = false
        rendered = false
        controls.visibility = INVISIBLE
        starting.visibility = VISIBLE
        viewport.addView(next.view, LayoutParams(WIDE, WIDE))
        card.visibility = VISIBLE
        card.keepScreenOn = true
        next.afterRender {
            if (preview === next) {
                rendered = true
                starting.visibility = GONE
                animateFrame(1f)
            }
        }
        return next
    }

    override fun hide() {
        val previous = preview ?: return
        // The return animation only draws the voice field. No camera surface or last frame survives.
        preview = null
        rendered = false
        starting.visibility = GONE
        card.keepScreenOn = false
        card.visibility = GONE
        viewport.removeAllViews()
        runCatching { previous.release() }
        animateFrame(0f)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        frame.resize(w, h)
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        if (child !== card) return super.drawChild(canvas, child, drawingTime)
        if (!rendered || frame.progress == 0f) return false
        val save = canvas.save()
        canvas.clipPath(frame.aperture)
        val more = super.drawChild(canvas, child, drawingTime)
        canvas.restoreToCount(save)
        return more
    }

    private fun animateFrame(target: Float) {
        transition?.cancel()
        transition = null
        fun apply(amount: Float) {
            frame.reveal(amount)
            controls.alpha = ((amount - .86f) / .14f).coerceIn(0f, 1f)
            controls.visibility = if (rendered && controls.alpha > 0) VISIBLE else INVISIBLE
            orbit.invalidate()
            invalidate()
        }
        if (!ValueAnimator.areAnimatorsEnabled() || !isShown || !activity.cameraVisible || frame.progress == target)
            return apply(target)
        transition = ValueAnimator.ofFloat(frame.progress, target).apply {
            duration = if (target > 0) 620L else 500L
            interpolator = PathInterpolator(.32f, 0f, .18f, 1f)
            addUpdateListener { apply(it.animatedValue as Float) }
            start()
        }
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
        val needsConsent = camera.checks.canDescribe && Talk.automaticCamera == null
        if (control != CameraControl.ASK && !needsConsent) return request()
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
    val automatic = if (mode == "chatgpt" && frameCheck) {
        val choice = CheckBox(this).apply {
            text = ui("Bilder automatisch prüfen", "Check images automatically")
            setTextColor(light)
            textSize = 16f
            typeface = resources.getFont(R.font.manrope)
            buttonTintList = android.content.res.ColorStateList.valueOf(lilac)
            isChecked = Talk.automaticCamera ?: true
            minHeight = dp(48)
        }
        box.add(choice, top = 8)
        box.add(label(ui("Beim Start, bei Motivwechseln und bei Bildfragen sendet dein Handy einzelne Bilder über deinen Server an Codex. Bis zu sechs pro Minute nutzen dein ChatGPT-Kontingent. Ohne Automatik kannst du Bilder über die Kameraoptionen prüfen.",
            "When sharing starts, the view changes or you ask about the scene, your phone sends individual frames through your server to Codex. Up to six per minute use your ChatGPT allowance. Turn this off to check images manually in camera options."), 14, soft))
        choice
    } else {
        box.add(label(if (mode == "chatgpt") ui("Live-Bilderkennung über Codex ist experimentell.",
            "Live vision via Codex is experimental.") else ui("Die OpenAI API berechnet bei aktiver Kamera den Videotarif.",
            "The OpenAI API charges the video rate while sharing."), 14, soft), top = 10)
        null
    }
    box.add(label(ui("„Kamera an“ · „Kamera wechseln“ · „Kamera aus“",
        "“Camera on” · “Switch camera” · “Camera off”"), 14, lilac, true), top = 16)
    fun choose(control: CameraControl) {
        Talk.cameraControl(mode, control, automatic?.isChecked)
        panel.dismiss()
        start?.invoke()
    }
    box.add(button(ui("Mit Sprache und Taste", "Voice and touch")) { choose(CameraControl.VOICE) }, top = 20)
    box.add(button(ui("Nur per Taste", "Touch only"), false) { choose(CameraControl.TOUCH) }, top = 8)
    panel.setOnDismissListener { dismiss() }
    panel.show()
    return panel
}
