package dev.t3talk

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.content.ClipboardManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

internal const val WIDE = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
internal val ink = 0xff100e18.toInt()
internal val sheetColor = 0xff1a1624.toInt()
internal val light = 0xfff7f4ff.toInt()
internal val soft = 0xffbcb2cd.toInt()
internal val lilac = 0xffc5a8ff.toInt()
internal val pink = 0xffff8397.toInt()
internal val green = 0xff8cdfc1.toInt()
internal val quiet = 0xff251f32.toInt()

internal fun Context.dp(n: Int) = if (n < 0) n else (resources.displayMetrics.density * n).roundToInt()
internal fun Context.rounded(tint: Int, radius: Int = 24, edge: Int = 0) = GradientDrawable().apply {
    cornerRadius = dp(radius).toFloat()
    setColor(tint)
    if (edge != 0) setStroke(dp(1), edge)
}
internal fun Context.press(tint: Int = 0, radius: Int = 24, edge: Int = 0) =
    RippleDrawable(ColorStateList.valueOf(0x33cdaaff), rounded(tint, radius, edge), rounded(Color.WHITE, radius))

internal fun Context.line(horizontal: Boolean = true) = LinearLayout(this).apply {
    orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
    gravity = Gravity.CENTER_VERTICAL
}
internal fun Context.label(message: String, size: Int = 16, tint: Int = light, bold: Boolean = false) =
    TextView(this).apply {
        text = message
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
        setTextColor(tint)
        typeface = resources.getFont(R.font.manrope)
        fontVariationSettings = if (bold) "'wght' 750" else "'wght' 500"
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
        setLineSpacing(dp(2).toFloat(), 1f)
    }

internal fun TextView.single() = apply {
    isSingleLine = true
    ellipsize = TextUtils.TruncateAt.END
}
internal fun View.pad(h: Int, v: Int = h) {
    setPadding(context.dp(h), context.dp(v), context.dp(h), context.dp(v))
}
internal fun Context.image(res: Int, tint: Int = light) = ImageView(this).apply {
    setImageResource(res)
    setColorFilter(tint)
    scaleType = ImageView.ScaleType.FIT_CENTER
}
internal fun Context.circle(icon: Int, description: String, size: Int, buttonSize: Int = 56, tint: Int = light,
                            fill: Int = quiet, action: () -> Unit) =
    image(icon, tint).apply {
        background = press(fill, 100)
        pad((buttonSize - size) / 2)
        contentDescription = description
        isFocusable = true
        setOnClickListener { action() }
    }

internal fun Context.button(message: String, positive: Boolean = true, action: () -> Unit) =
    label(message, 16, if (positive) 0xff30184b.toInt() else lilac, true).apply {
        gravity = Gravity.CENTER
        background = press(if (positive) lilac else quiet, 30)
        minHeight = dp(54)
        pad(16, 13)
        isFocusable = true
        setOnClickListener { action() }
    }

// Read only plain text, only on an explicit paste tap. Never resolve a clipboard URI.
internal fun Context.pastedText(): String = runCatching {
    getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()?.trim()
}.getOrNull().orEmpty()

internal fun <T : View> LinearLayout.add(v: T, w: Int = WIDE, h: Int = WRAP, weight: Float = 0f,
                                      top: Int = 0, start: Int = 0, end: Int = 0): T {
    val c = context
    addView(v, LinearLayout.LayoutParams(c.dp(w), c.dp(h), weight).apply {
        topMargin = c.dp(top)
        marginStart = c.dp(start)
        marginEnd = c.dp(end)
    })
    return v
}
internal fun LinearLayout.gap(height: Int = 0, weight: Float = 0f) {
    add(View(context), 1, height, weight)
}

internal class Backdrop(context: Context) : FrameLayout(context) {
    private val paint = Paint()
    init { setWillNotDraw(false) }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w == 0 || h == 0) return
        paint.shader = RadialGradient(w * .5f, h * .41f, h * .54f, intArrayOf(
            0xff321e48.toInt(), 0xff171220.toInt(), ink,
        ), floatArrayOf(0f, .52f, 1f), Shader.TileMode.CLAMP)
    }
    override fun onDraw(canvas: Canvas) { canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint) }
}

internal fun Context.row(icon: Int, title: String, detail: String? = null, color: Int = light,
                        checked: Boolean = false, action: (() -> Unit)? = null) = line().apply {
    minimumHeight = dp(58)
    pad(4, 12)
    if (icon != 0) add(image(icon, if (color == light) lilac else color), 23, 23, end = 15)
    val words = add(line(false), 0, WRAP, 1f)
    words.add(label(title, 16, color, true))
    if (!detail.isNullOrBlank()) words.add(label(detail, 13, soft), top = 5)
    if (action != null) {
        add(image(if (checked) R.drawable.check else R.drawable.arrow, if (checked) green else soft), 19, 19, start = 10)
        background = press(0, 12)
        isFocusable = true
        setOnClickListener { action() }
    }
}

/** A resizable bottom panel. The title and close button remain reachable above long results. */
internal class Panel(val host: Activity, title: String) : Dialog(host, android.R.style.Theme_Material_Dialog_NoActionBar) {
    var followsDestination = false
    var updateChat: (() -> Unit)? = null
    val column = host.line(false)
    private val container = host.line(false)
    private val scroller = ScrollView(host)
    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setTitle(title)
        val header = host.line()
        header.add(host.label(title, 22, light, true), 0, WRAP, 1f)
        header.add(host.circle(R.drawable.close, "Schließen", 20, 46, light, 0) { dismiss() }, 46, 46)
        container.apply {
            background = host.rounded(sheetColor, 28, 0x16ffffff)
            setPadding(host.dp(20), host.dp(10), host.dp(16), host.dp(14))
            add(header)
        }
        scroller.isFillViewport = false
        scroller.isVerticalScrollBarEnabled = false
        column.setPadding(0, host.dp(10), host.dp(4), host.dp(10))
        scroller.addView(column)
        container.add(scroller, WIDE, WRAP)
        setContentView(container)
        window?.apply {
            setGravity(Gravity.BOTTOM)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(.58f)
            @Suppress("DEPRECATION")
            setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setDecorFitsSystemWindows(true)
        }
        setCanceledOnTouchOutside(true)
    }
    fun pin(view: View) {
        container.addView(view, 1, LinearLayout.LayoutParams(WIDE, WRAP).apply { bottomMargin = host.dp(6) })
    }

    fun scrollToMessage(message: View) {
        column.post {
            if (!isShowing || !message.isShown) return@post
            val rect = android.graphics.Rect(0, 0, message.width, message.height)
            column.offsetDescendantRectToMyCoords(message, rect)
            scroller.scrollTo(0, (rect.top - host.dp(18)).coerceAtLeast(0))
        }
    }

    override fun show() {
        if (host.isFinishing || host.isDestroyed) return
        super.show()
        val root = host.window.decorView
        val width = min(root.width.takeIf { it > 0 } ?: host.resources.displayMetrics.widthPixels, host.dp(560))
        val height = root.height.takeIf { it > 0 } ?: host.resources.displayMetrics.heightPixels
        window?.setLayout(width, WRAP)
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val maxHeight = (height * .85).roundToInt() - (container.height - scroller.height)
            if (scroller.height > maxHeight && maxHeight > 0) {
                val lp = scroller.layoutParams
                lp.height = maxHeight
                scroller.layoutParams = lp
            }
        }
    }
}

// TypefaceSpan(Typeface) requires API 28. Keep the timer monospaced on Android 8 too.
internal class TimerFont(private val font: Typeface) : android.text.style.MetricAffectingSpan() {
    override fun updateMeasureState(paint: android.text.TextPaint) { paint.typeface = font }
    override fun updateDrawState(paint: android.text.TextPaint) { paint.typeface = font }
}
