package dev.t3talk

import android.Manifest
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import kotlin.math.min

/** The assistant role provides its own trusted window. No "draw over apps" permission is needed here. */
internal class AssistantWindow(context: Context) : VoiceInteractionSession(context) {
    private var card: CompactBar? = null
    private var shown = false
    private var requested = false
    private var connected = false
    private var opening = false
    private val listener: () -> Unit = { main.post { advance() } }

    override fun onCreateContentView(): View {
        window.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            setDimAmount(0f)
        }
        val root = FrameLayout(context)
        val bar = CompactBar(context, { dx, dy ->
            card?.let {
                val pos = it.layoutParams as FrameLayout.LayoutParams
                pos.leftMargin = (pos.leftMargin + dx).coerceIn(0, (root.width - it.width).coerceAtLeast(0))
                pos.topMargin = (pos.topMargin + dy).coerceIn(0, (root.height - it.height).coerceAtLeast(0))
                it.layoutParams = pos
            }
        }, { open(requestStart = false) })
        bar.cancelConnecting = { hide() }
        card = bar
        val params = FrameLayout.LayoutParams(context.barWidth(), WRAP, Gravity.TOP or Gravity.START)
        params.topMargin = context.initialBarTop(context.resources.displayMetrics.heightPixels, context.dp(114))
        root.addView(bar, params)
        root.addOnLayoutChangeListener { _, l, t, r, b, pl, pt, pr, pb ->
            val w = r - l
            val h = b - t
            if ((w != pr - pl || h != pb - pt) && w > 0 && h > 0) {
                val pos = bar.layoutParams as FrameLayout.LayoutParams
                pos.width = min(w - context.dp(16), context.dp(392))
                pos.leftMargin = (w - pos.width) / 2
                pos.topMargin = context.initialBarTop(h, bar.measuredHeight)
                bar.layoutParams = pos
            }
        }
        return root
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        val view = card ?: return
        val xy = IntArray(2)
        view.getLocationInWindow(xy)
        outInsets.touchableRegion.set(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        if (Talk.call == null && !Talk.starting) VoiceTiming.assistant()
        opening = false
        requested = Talk.starting
        connected = false
        shown = true
        Talk.assistantChanged = listener
        Talk.assistantVisible = true
        Talk.initialize(context)
        listener()
    }

    private fun advance() {
        if (!shown || opening) return
        if (connected && Talk.call == null) {
            finish()
            return
        }
        if (context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            open(requestStart = true)
            return
        }
        if (Talk.loading && Talk.call == null && !connected) return
        if (!Talk.compact || !Talk.paired || Talk.catalog == null ||
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            open(requestStart = true)
            return
        }
        when {
            Talk.call != null -> {
                connected = true
                // With permission the service can keep the card visible across task switches.
                if (Talk.foreground) {
                    // The open Talk activity already owns the controls. Avoid showing a
                    // second surface over the same call on repeated assistant gestures.
                    hide()
                } else if (Talk.floating && context.overlayAllowed()) {
                    Talk.assistantVisible = false
                    if (Talk.floatingVisible) hide() else Talk.assistantVisible = true
                }
            }
            !requested -> {
                requested = true
                Talk.error = null
                runCatching { Talk.start(context) }
                    .onFailure { open(requestStart = true) }
            }
            Talk.error != null -> open(requestStart = Talk.blockedStart)
        }
    }

    private fun open(requestStart: Boolean) {
        if (!shown || opening) return
        opening = true
        val intent = Intent(context, MainActivity::class.java).setAction(if (requestStart) Intent.ACTION_ASSIST else FULL)
        // startAssistantActivity creates a second task in the system assistant layer.
        // Reuse the launcher task, even when the assistant arrived over another application.
        if (!bringTalkToFront(context, intent)) {
            opening = false
            Talk.error = "Bitte öffne Purple Prompt über das App-Symbol."
            Talk.notifyUi()
        }
        hide()
    }

    private fun detach() {
        shown = false
        if (Talk.assistantChanged === listener) {
            Talk.assistantChanged = null
            Talk.assistantVisible = false
        }
    }

    override fun onHide() { detach(); super.onHide() }
    override fun onDestroy() { detach(); card = null; super.onDestroy() }
}

internal fun bringTalkToFront(context: Context, target: Intent = Intent(context, MainActivity::class.java).setAction(FULL)): Boolean {
    target.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val existing = runCatching {
        context.getSystemService(ActivityManager::class.java).appTasks.firstOrNull { task ->
            val base = task.taskInfo.baseIntent.component
            base?.packageName == context.packageName && base.className in setOf(
                MainActivity::class.java.name, "dev.t3talk.Launcher", MainActivity.AssistantComponent,
            )
        }
    }.getOrNull()
    if (existing != null && runCatching { existing.startActivity(context, target, null) }.isSuccess) return true
    return runCatching { context.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
}
