package dev.t3talk

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** The system assistant surface and the optional cross-app window use the very same controls. */
@android.annotation.SuppressLint("ViewConstructor") // Created only in code with window callbacks.
internal class CompactBar(
    context: Context,
    private val move: (Int, Int) -> Unit,
    private val expand: () -> Unit,
) : LinearLayout(context) {
    val orbit = Orbit(context)
    private val state: TextView
    private val subtitle: TextView
    private val detail: TextView
    private val counter: TextView
    private val mute: ImageView
    private val lightDot: View
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var drag = false
    private var originX = 0f
    private var originY = 0f
    private var prevX = 0f
    private var prevY = 0f
    private var wasMuted: Boolean? = null
    private val refresh = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            render()
            postDelayed(this, 600)
        }
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xfc2c203e.toInt(), 0xfd191622.toInt(), 0xfd14121d.toInt())).apply {
            cornerRadius = context.dp(28).toFloat()
            setStroke(context.dp(1), 0x5bcbb4ef)
        }
        elevation = context.dp(9).toFloat()
        pad(12, 8)
        add(View(context).apply { background = context.rounded(0x56e5d5fc, 3) }, 31, 3)
        val top = add(context.line(), top = 1)
        val small = resources.configuration.screenWidthDp < 360
        val edge = if (small) 45 else 57
        top.add(orbit, edge, edge)
        val description = top.add(context.line(false), 0, WRAP, 1f, start = 2, end = 2)
        state = description.add(context.label("Verbinde …", 17, light, true).single(), WIDE, 24)
        state.setAutoSizeTextTypeUniformWithConfiguration(11, 17, 1, TypedValue.COMPLEX_UNIT_SP)
        subtitle = description.add(context.label("", 12, lilac).single().apply { ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }, top = 1)
        top.add(context.circle(R.drawable.expand, "Vollbild", 21, 48, lilac, Color.TRANSPARENT, expand), 48, 48)
        mute = top.add(context.circle(R.drawable.mic_off, "Stummschalten", 21, 48) {
            if (Talk.call != null) CallService.action(context, CallService.MUTE)
        }, 48, 48)
        top.add(context.circle(R.drawable.call_end, "Auflegen", 23, 48, 0xff3a0c1a.toInt(), pink) {
            if (Talk.call != null) CallService.action(context, CallService.END)
            else cancelConnecting?.invoke()
        }, 48, 48, start = if (small) 4 else 8)
        val bottom = add(context.line(), top = 3, start = 9, end = 9)
        lightDot = bottom.add(View(context), 6, 6, end = 8)
        detail = bottom.add(context.label("", 14, light, true), 0, WRAP, 1f)
        detail.maxLines = 2
        detail.ellipsize = android.text.TextUtils.TruncateAt.END
        counter = bottom.add(context.label("", 12, lilac), WRAP, WRAP, start = 6)
        setPadding(paddingLeft, paddingTop, paddingRight, context.dp(11))
        isClickable = true
        setOnClickListener { expand() }
        render()
    }

    var cancelConnecting: (() -> Unit)? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Talk.bars.add(this)
        post(refresh)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(refresh)
        Talk.bars.remove(this)
        super.onDetachedFromWindow()
    }

    fun render() {
        val call = Talk.call
        val status = call?.status ?: if (Talk.error != null) "Verbindung prüfen" else "Verbinde …"
        val voice = context.callLabel(status)
        if (state.text != voice) state.text = voice
        val elapsed = call?.began?.takeIf { it > 0L }?.let { (SystemClock.elapsedRealtime() - it) / 1000 }
        val project = Talk.target?.title ?: Talk.catalog?.project(Talk.projectId) ?: "GPT-Live"
        val clock = if (elapsed == null) project else String.format(Locale.ROOT, "%s · %02d:%02d", project, elapsed / 60, elapsed % 60)
        if (subtitle.text != clock) subtitle.text = clock
        val work = call?.let { WorkStatus.current(it.jobs.threads, it.sending, Talk.catalog) }
        val visible = work?.takeUnless { call?.navigation == true || call?.buffered == true }
        val info = when {
            call == null -> Talk.error ?: project
            call.navigation -> context.ui("Mikrofon und Stimme pausieren", "Mic and voice paused")
            call.buffered -> context.ui("GPT-Live wird verbunden …", "Connecting to GPT-Live…")
            visible != null -> context.callLabel(visible.action)
            call.hint.isNotBlank() -> call.hint
            else -> project + "   ·   " + call.route
        }
        if (detail.text != info) detail.text = info
        val counts = call?.jobs?.let { context.summaryOf(it) }.orEmpty()
        val trailing = when {
            visible == null -> ""
            visible.more > 0 -> "+" + visible.more
            counts.length <= 21 && (width == 0 || width >= context.dp(340)) -> counts
            else -> ""
        }
        if (trailing != counter.text) counter.text = trailing
        counter.visibility = if (trailing.isEmpty()) GONE else VISIBLE
        val muted = call?.muted == true
        if (muted != wasMuted) {
            mute.setImageResource(if (muted) R.drawable.mic else R.drawable.mic_off)
            mute.contentDescription = if (muted) "Mikrofon einschalten" else "Stummschalten"
            mute.background = context.press(if (muted) 0xff733754.toInt() else 0xff3c334a.toInt(), 100)
            wasMuted = muted
        }
        orbit.mode = when {
            muted || call?.navigation == true -> Orbit.Mode.MUTED
            call?.finishing == true -> Orbit.Mode.SPEAKING
            call?.listening != true -> Orbit.Mode.CONNECTING
            status == "Ich antworte" -> Orbit.Mode.SPEAKING
            else -> Orbit.Mode.LISTENING
        }
        val color = visible?.tone?.color ?: if (muted) pink else if (call?.listening == true) green else lilac
        if (lightDot.tag != color) {
            lightDot.background = context.rounded(color)
            lightDot.tag = color
        }
    }

    // Only the non-button part is draggable. Taps elsewhere stay with the foreground app.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                originX = event.rawX; originY = event.rawY
                prevX = originX; prevY = originY
                drag = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.rawX - originX) + abs(event.rawY - originY) > slop) drag = true
                if (drag) {
                    move((event.rawX - prevX).roundToInt(), (event.rawY - prevY).roundToInt())
                    prevX = event.rawX; prevY = event.rawY
                }
            }
            MotionEvent.ACTION_UP -> if (!drag) performClick()
            MotionEvent.ACTION_CANCEL -> drag = false
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
