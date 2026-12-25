package dev.t3talk

import android.Manifest
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.voice.VoiceInteractionSession
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout

/** The assistant role provides its own trusted window. No "draw over apps" permission is needed here. */
internal open class AssistantWindow(
    context: Context,
    private val bringToFront: (Context, Intent) -> Boolean = ::bringTalkToFront,
) : VoiceInteractionSession(context) {
    private var container: FrameLayout? = null
    private var card: CompactBar? = null
    private var shown = false
    private var shownAtMs = 0L
    private var requested = false
    private var connected = false
    private var opening = false
    private var openFailed = false
    private var retriedCatalog = false
    private var usedAssistantActivity = false
    private var openTimeout: Runnable? = null
    private val listener: () -> Unit = { main.post { advance() } }

    override fun onCreateContentView(): View {
        AssistantTrace.record(context, "vis.createView")
        runCatching { window?.window }.getOrNull()?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            setDimAmount(0f)
        }
        val root = FrameLayout(context)
        container = root
        val bar = CompactBar(context, { dx, dy ->
            card?.let {
                val pos = it.layoutParams as FrameLayout.LayoutParams
                pos.leftMargin = (pos.leftMargin + dx).coerceIn(0, (root.width - it.width).coerceAtLeast(0))
                pos.topMargin = (pos.topMargin + dy).coerceIn(0, (root.height - it.height).coerceAtLeast(0))
                it.layoutParams = pos
            }
        }, {
            openFailed = false
            open(requestStart = false)
        })
        bar.cancelConnecting = { hide() }
        card = bar
        val area = windowArea(context)
        val initialWidth = context.barWidth(area.width)
        val params = FrameLayout.LayoutParams(initialWidth, WRAP, Gravity.TOP or Gravity.START).apply {
            leftMargin = ((area.width - initialWidth) / 2).coerceAtLeast(0)
            topMargin = context.initialBarTop(area.height, context.dp(114), area.bottomInset)
        }
        root.addView(bar, params)
        root.addOnLayoutChangeListener { _, l, t, r, b, pl, pt, pr, pb ->
            val w = r - l
            val h = b - t
            if ((w != pr - pl || h != pb - pt) && w > 0 && h > 0) {
                main.post { positionCard(root, bar) }
            }
        }
        return root
    }

    private fun positionCard(root: FrameLayout? = container, bar: CompactBar? = card) {
        if (root == null || bar == null) return
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return
        val bottomInset = if (Build.VERSION.SDK_INT >= 30) {
            root.rootWindowInsets
                ?.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                ?.bottom ?: 0
        } else 0
        val pos = bar.layoutParams as FrameLayout.LayoutParams
        val targetWidth = context.barWidth(w)
        val targetLeft = ((w - targetWidth) / 2).coerceAtLeast(0)
        val targetTop = context.initialBarTop(h, bar.measuredHeight, bottomInset)
        if (pos.width != targetWidth || pos.leftMargin != targetLeft || pos.topMargin != targetTop) {
            pos.width = targetWidth
            pos.leftMargin = targetLeft
            pos.topMargin = targetTop
            bar.layoutParams = pos
        }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        val view = card
        if (view == null || view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) {
            outInsets.touchableRegion.setEmpty()
            return
        }
        val xy = IntArray(2)
        view.getLocationInWindow(xy)
        outInsets.touchableRegion.set(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        if (Talk.call == null && !Talk.starting) VoiceTiming.assistant()
        cancelOpenTimeout()
        shownAtMs = SystemClock.elapsedRealtime()
        opening = false
        openFailed = false
        usedAssistantActivity = false
        retriedCatalog = false
        requested = Talk.starting
        connected = Talk.call != null
        shown = true
        card?.let { bar ->
            bar.visibility = View.VISIBLE
            bar.render()
            container?.let { root ->
                if (root.width > 0 && root.height > 0) main.post { positionCard(root, bar) }
            }
        }
        Talk.initialize(context)
        AssistantTrace.record(
            context,
            "vis.onShow flags=0x${showFlags.toString(16)} compact=${Talk.compact} paired=${Talk.paired} cat=${Talk.catalog != null} call=${Talk.call != null} fg=${Talk.foreground}/${Talk.resumed}",
        )
        Talk.assistantChanged = listener
        // Keep the trusted TYPE_VOICE_INTERACTION surface visible on assistant launch.
        // FloatingCall (TYPE_APPLICATION_OVERLAY) takes over automatically in onHide()
        // when the user switches apps, preventing OEMs (e.g. HyperOS) from hiding a
        // background overlay immediately after the side button is pressed.
        Talk.assistantVisible = true
        listener()
    }

    override fun onCloseSystemDialogs() {
        val elapsed = SystemClock.elapsedRealtime() - shownAtMs
        // Android / OEMs can emit closeSystemDialogs as part of the power-button assist
        // invocation itself. Ignore that transient startup broadcast so the compact card
        // does not vanish while the call connects in the background.
        if (shown && elapsed < CLOSE_DIALOGS_GRACE_MS) {
            AssistantTrace.record(context, "vis.closeDialogs ignored(+${elapsed}ms)")
            return
        }
        AssistantTrace.record(context, "vis.closeDialogs hide(+${elapsed}ms)")
        super.onCloseSystemDialogs()
    }

    override fun onLockscreenShown() {
        AssistantTrace.record(context, "vis.lockscreen")
        super.onLockscreenShown()
    }

    override fun onBackPressed() {
        AssistantTrace.record(context, "vis.backPressed")
        super.onBackPressed()
    }

    private fun advance() {
        if (!shown) return
        if (opening) {
            if (Talk.screenVisible) {
                AssistantTrace.record(context, "vis.openDone fg")
                cancelOpenTimeout()
                hide()
            }
            return
        }
        if (connected && Talk.call == null) {
            AssistantTrace.record(context, "vis.callEnded finish")
            finish()
            return
        }
        if (context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            AssistantTrace.record(context, "vis.keyguard -> open")
            open(requestStart = Talk.call == null)
            return
        }
        if (Talk.loading && Talk.call == null && !connected) return
        val hasMic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (Talk.compact && Talk.paired && Talk.catalog == null && Talk.call == null && !retriedCatalog && hasMic) {
            retriedCatalog = true
            AssistantTrace.record(context, "vis.refreshCatalog")
            Talk.refresh()
            return
        }
        if (!Talk.compact || !Talk.paired || Talk.catalog == null || !hasMic) {
            AssistantTrace.record(context, "vis.open compact=${Talk.compact} paired=${Talk.paired} cat=${Talk.catalog != null} mic=$hasMic")
            open(requestStart = Talk.call == null)
            return
        }
        when {
            Talk.call != null -> {
                val firstConnect = !connected
                connected = true
                if (Talk.screenVisible) {
                    // The open Talk activity already owns the controls. Avoid showing a
                    // second surface over the same call on repeated assistant gestures.
                    AssistantTrace.record(context, "vis.callActive fg -> hide")
                    hide()
                } else {
                    if (firstConnect) {
                        val root = container
                        val bar = card
                        AssistantTrace.record(
                            context,
                            "vis.callActive card root=${root?.width ?: 0}x${root?.height ?: 0} bar=${bar?.width ?: 0}x${bar?.height ?: 0}",
                        )
                    }
                    Talk.assistantVisible = true
                    card?.render()
                }
            }
            !requested -> {
                requested = true
                Talk.error = null
                runCatching { Talk.start(context) }
                    .onSuccess { AssistantTrace.record(context, "vis.startCall ok") }
                    .onFailure {
                        AssistantTrace.record(context, "vis.startCall fail=${it.javaClass.simpleName}")
                        open(requestStart = true)
                    }
            }
            Talk.error != null -> {
                AssistantTrace.record(context, "vis.callErr blocked=${Talk.blockedStart}")
                open(requestStart = Talk.blockedStart)
            }
        }
    }

    private fun cancelOpenTimeout() {
        openTimeout?.let(main::removeCallbacks)
        openTimeout = null
    }

    private fun open(requestStart: Boolean) {
        if (!shown || opening || openFailed) return
        opening = true
        usedAssistantActivity = false
        cancelOpenTimeout()
        val intent = Intent(context, MainActivity::class.java).setAction(if (requestStart) Intent.ACTION_ASSIST else FULL)
        // First try reusing the existing launcher task (keeps a single Android task).
        // Do not hide immediately: on Android 14+ BAL can silently abort Context/AppTask
        // starts without throwing. Wait until MainActivity actually resumes, and fall back
        // to VoiceInteractionSession.startAssistantActivity (trusted BAL token) if needed.
        val started = bringToFront(context, intent)
        AssistantTrace.record(context, "vis.bringToFront start=$requestStart ok=$started fg=${Talk.screenVisible}")
        if (Talk.screenVisible) {
            hide()
            return
        }
        if (!started) {
            fallbackAssistantActivity(intent)
            return
        }
        val check = Runnable {
            openTimeout = null
            if (!shown || !opening) return@Runnable
            if (Talk.screenVisible) {
                hide()
            } else {
                AssistantTrace.record(context, "vis.bringToFront timeout -> fallback")
                fallbackAssistantActivity(intent)
            }
        }
        openTimeout = check
        main.postDelayed(check, OPEN_VERIFY_MS)
    }

    private fun fallbackAssistantActivity(intent: Intent) {
        if (!shown) return
        if (!usedAssistantActivity) {
            usedAssistantActivity = true
            val launchResult = runCatching {
                startAssistantActivity(Intent(intent))
            }
            AssistantTrace.record(
                context,
                if (launchResult.isSuccess) "vis.startAssistAct ok"
                else "vis.startAssistAct fail=${launchResult.exceptionOrNull()?.javaClass?.simpleName}",
            )
            if (launchResult.isSuccess) {
                val verify = Runnable {
                    openTimeout = null
                    if (!shown || !opening) return@Runnable
                    if (Talk.screenVisible) {
                        hide()
                    } else {
                        AssistantTrace.record(context, "vis.startAssistAct timeout keepCard")
                        // Still not foregrounded (e.g. secure keyguard). Keep the compact
                        // surface visible instead of hiding into an invisible state.
                        opening = false
                        openFailed = true
                        card?.render()
                    }
                }
                openTimeout = verify
                main.postDelayed(verify, OPEN_VERIFY_MS)
                return
            }
        }
        opening = false
        openFailed = true
        Talk.error = "Bitte öffne Purple Prompt über das App-Symbol."
        Talk.notifyUi()
        card?.render()
    }

    private fun detach() {
        cancelOpenTimeout()
        shown = false
        opening = false
        openFailed = false
        if (Talk.assistantChanged === listener) {
            Talk.assistantChanged = null
            Talk.assistantVisible = false
        }
    }

    override fun onHide() {
        AssistantTrace.record(context, "vis.onHide call=${Talk.call != null}")
        detach()
        super.onHide()
    }

    override fun onDestroy() {
        AssistantTrace.record(context, "vis.onDestroy")
        detach()
        card = null
        container = null
        super.onDestroy()
    }

    companion object {
        internal const val OPEN_VERIFY_MS = 450L
        internal const val CLOSE_DIALOGS_GRACE_MS = 650L
    }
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
    if (existing != null) {
        runCatching { existing.moveToFront() }
        if (runCatching { existing.startActivity(context, target, null) }.isSuccess) return true
    }
    return runCatching { context.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
}
