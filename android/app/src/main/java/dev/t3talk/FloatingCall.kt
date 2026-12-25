package dev.t3talk

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import kotlin.math.min
import kotlin.math.roundToInt

internal const val FULL = "dev.t3talk.FULL"
internal data class WindowArea(val width: Int, val height: Int, val bottomInset: Int)
internal fun Context.overlayAllowed() = Settings.canDrawOverlays(this)
internal fun Context.barWidth(availableWidth: Int = resources.displayMetrics.widthPixels) =
    min((availableWidth - dp(16)).coerceAtLeast(dp(200)), dp(392))
internal fun Context.initialBarTop(height: Int, barHeight: Int, bottomInset: Int = 0): Int {
    val effectiveHeight = barHeight.takeIf { it > 0 } ?: dp(114)
    val margin = maxOf(dp(if (height < dp(500)) 18 else 99), bottomInset + dp(16))
    return (height - effectiveHeight - margin).coerceAtLeast(dp(8))
}
internal fun windowArea(context: Context, wm: WindowManager? = context.getSystemService(WindowManager::class.java)): WindowArea {
    if (Build.VERSION.SDK_INT >= 30 && wm != null) {
        val metrics = wm.currentWindowMetrics
        val bounds = metrics.bounds
        if (bounds.width() > 0 && bounds.height() > 0) {
            val bottom = metrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                .bottom
            return WindowArea(bounds.width(), bounds.height(), bottom)
        }
    }
    val dm = context.resources.displayMetrics
    return WindowArea(dm.widthPixels, dm.heightPixels, 0)
}

/** Window for switching apps. It exists only during an active call, never on a locked screen. */
internal class FloatingCall(private val app: CallService) {
    private var window: CompactBar? = null
    private var manager: WindowManager? = null
    private var xFraction = .5f
    private var yFraction: Float? = null
    private val power = app.getSystemService(PowerManager::class.java)
    private val lock = app.getSystemService(KeyguardManager::class.java)
    private val state = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            sync(forceScreenOff = intent.action == Intent.ACTION_SCREEN_OFF)
        }
    }

    init {
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(state, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(state, filter)
        Talk.overlayChanged = { sync() }
    }

    fun sync(forceScreenOff: Boolean = false) {
        val interactive = !forceScreenOff && power.isInteractive
        val shouldShow = interactive && !lock.isKeyguardLocked && Talk.call != null &&
            !Talk.foreground && !Talk.assistantVisible && Talk.floating && app.overlayAllowed()
        if (!shouldShow) remove()
        else if (window == null) {
            try {
                show()
                AssistantTrace.record(app, "float.show ok")
            } catch (e: RuntimeException) {
                AssistantTrace.record(app, "float.show fail=${e.javaClass.simpleName}")
                remove()
                Toast.makeText(app, "Kompaktansicht nicht verfügbar. Das Gespräch läuft weiter.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun show() {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val context = if (Build.VERSION.SDK_INT >= 30) {
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            app.createDisplayContext(display).createWindowContext(type, null)
        } else app
        val wm = context.getSystemService(WindowManager::class.java)
        manager = wm
        val area = windowArea(context, wm)
        val layout = WindowManager.LayoutParams(context.barWidth(area.width), WRAP, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT)
        layout.gravity = Gravity.TOP or Gravity.START
        layout.setTitle("Purple Prompt")
        val maxX = (area.width - layout.width).coerceAtLeast(0)
        val maxY = (area.height - context.dp(119) - area.bottomInset).coerceAtLeast(0)
        layout.x = (maxX * xFraction).roundToInt()
        layout.y = yFraction?.let { (maxY * it).roundToInt() }
            ?: context.initialBarTop(area.height, context.dp(114), area.bottomInset)
        val bar = CompactBar(context, { dx, dy ->
            window?.let { view ->
                layout.x = (layout.x + dx).coerceIn(0, maxX)
                layout.y = (layout.y + dy).coerceIn(0, maxY)
                xFraction = if (maxX == 0) .5f else layout.x.toFloat() / maxX
                yFraction = if (maxY == 0) 0f else layout.y.toFloat() / maxY
                runCatching { wm.updateViewLayout(view, layout) }.onFailure { remove() }
            }
        }, {
            if (!bringTalkToFront(app)) {
                Toast.makeText(app, "Vollbild über die Benachrichtigung öffnen.", Toast.LENGTH_LONG).show()
            }
        })
        wm.addView(bar, layout)
        bar.render()
        window = bar
        Talk.floatingVisible = true
    }

    fun rotate() { remove(); sync() }

    private fun remove() {
        val old = window
        window = null
        Talk.floatingVisible = false
        if (old != null) runCatching { manager?.removeViewImmediate(old) }
        manager = null
    }

    fun close() {
        Talk.overlayChanged = null
        remove()
        runCatching { app.unregisterReceiver(state) }
    }
}
