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
import android.view.WindowManager
import android.widget.Toast
import kotlin.math.min
import kotlin.math.roundToInt

internal const val FULL = "dev.t3talk.FULL"
internal fun Context.overlayAllowed() = Settings.canDrawOverlays(this)
internal fun Context.barWidth() = min(resources.displayMetrics.widthPixels - dp(16), dp(392))
internal fun Context.initialBarTop(height: Int, barHeight: Int) =
    (height - barHeight - dp(if (height < dp(500)) 18 else 99)).coerceAtLeast(dp(8))

/** Window for switching apps. It exists only during an active call, never on a locked screen. */
internal class FloatingCall(private val app: CallService) {
    private var window: CompactBar? = null
    private var manager: WindowManager? = null
    private var xFraction = .5f
    private var yFraction: Float? = null
    private var screenOn = app.getSystemService(PowerManager::class.java).isInteractive
    private val lock = app.getSystemService(KeyguardManager::class.java)
    private val state = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screenOn = intent.action != Intent.ACTION_SCREEN_OFF
            sync()
        }
    }

    init {
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(state, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(state, filter)
        Talk.overlayChanged = ::sync
    }

    fun sync() {
        val shouldShow = screenOn && !lock.isKeyguardLocked && Talk.call != null &&
            !Talk.foreground && !Talk.assistantVisible && Talk.floating && app.overlayAllowed()
        if (!shouldShow) remove()
        else if (window == null) {
            try {
                show()
            } catch (_: RuntimeException) {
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
        val layout = WindowManager.LayoutParams(context.barWidth(), WRAP, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT)
        layout.gravity = Gravity.TOP or Gravity.START
        layout.setTitle("T3 Talk")
        val metrics = context.resources.displayMetrics
        val maxX = (metrics.widthPixels - layout.width).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - context.dp(119)).coerceAtLeast(0)
        layout.x = (maxX * xFraction).roundToInt()
        layout.y = yFraction?.let { (maxY * it).roundToInt() }
            ?: context.initialBarTop(metrics.heightPixels, context.dp(114))
        val bar = CompactBar(context, { dx, dy ->
            window?.let { view ->
                layout.x = (layout.x + dx).coerceIn(0, maxX)
                layout.y = (layout.y + dy).coerceIn(0, maxY)
                xFraction = if (maxX == 0) .5f else layout.x.toFloat() / maxX
                yFraction = if (maxY == 0) 0f else layout.y.toFloat() / maxY
                runCatching { wm.updateViewLayout(view, layout) }.onFailure { remove() }
            }
        }, {
            val open = Intent(app, MainActivity::class.java).setAction(FULL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { app.startActivity(open) }.onFailure {
                Toast.makeText(app, "Vollbild über die Benachrichtigung öffnen.", Toast.LENGTH_LONG).show()
            }
        })
        wm.addView(bar, layout)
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
