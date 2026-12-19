package dev.t3talk

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import dev.t3talk.WorkStatus.Tone

internal val Tone.color: Int get() = when (this) {
    Tone.PROBLEM -> pink
    Tone.ATTENTION, Tone.QUEUED -> 0xffffce87.toInt()
    Tone.DONE -> green
    Tone.WORKING -> lilac
    Tone.INACTIVE -> soft
}

internal val Tone.icon: Int get() = when (this) {
    Tone.WORKING -> R.drawable.auto
    Tone.ATTENTION -> R.drawable.chat
    Tone.QUEUED -> R.drawable.timer
    Tone.DONE -> R.drawable.check
    Tone.PROBLEM -> R.drawable.refresh
    Tone.INACTIVE -> R.drawable.stop_icon
}

/** A single tap opens the run list. Keep the latest action and the title on different
 * lines so the scope or a long thread name can never push the action off the screen. */
@SuppressLint("ViewConstructor")
internal class WorkPanel(context: Context, private val open: () -> Unit) : LinearLayout(context) {
    private val config = resources.configuration
    private val narrow = config.screenWidthDp < 360
    private val flat = config.screenHeightDp < 480
    private val compact = flat || narrow || config.screenHeightDp < 650
    private val strip = context.line()
    private val summary = context.label("", 14, light, true)
    private val log = context.image(R.drawable.log, soft)
    private val idle = context.label("", 13, soft)
    private val words = context.line(false)
    private val title = context.label("", if (compact) 16 else 18, light, true)
    private val action = context.label("", 14, lilac, true)
    private val actor = context.label("", 14, soft)
    private val signal = WorkSignal(context)
    private var previous: WorkStatus? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        pad(if (narrow) 12 else 16, if (compact) 10 else 13)
        minimumHeight = context.dp(if (compact) 52 else 60)
        background = context.press(quiet, 22, 0x1bffffff)
        isFocusable = true
        setOnClickListener { open() }
        add(strip)
        strip.gravity = Gravity.CENTER_VERTICAL
        strip.add(signal, 19, 19, end = 9)
        strip.add(summary, 0, WRAP, 1f)
        strip.add(log, 21, 21, start = 6)
        add(idle, top = 5)
        idle.maxLines = if (flat) 2 else 3
        idle.ellipsize = TextUtils.TruncateAt.END
        add(words, top = if (flat) 5 else 10)
        words.add(title, WIDE, if (flat) 22 else WRAP)
        title.maxLines = if (flat) 1 else 2
        title.ellipsize = TextUtils.TruncateAt.END
        title.letterSpacing = -.013f
        // The entire step is visible. The actor yields space first on a narrow phone.
        val detail = words.add(context.line(), top = if (compact) 4 else 6)
        detail.add(action, WRAP, WRAP)
        detail.add(actor.single(), 0, WRAP, 1f, start = 7)
        action.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        if (flat) {
            action.setAutoSizeTextTypeUniformWithConfiguration(11, 14, 1, TypedValue.COMPLEX_UNIT_SP)
            title.setAutoSizeTextTypeUniformWithConfiguration(12, 16, 1, TypedValue.COMPLEX_UNIT_SP)
        }
    }

    fun render(call: LiveCall?, session: ConversationJobs?, error: String?) {
        val work = WorkStatus.current(session?.threads.orEmpty(), call?.sending == true, Talk.catalog)
        val head = session?.let { context.summaryOf(it) }?.takeUnless { call?.sending == true && session.threads.isEmpty() }
            ?: context.callLabel(if (call?.sending == true) "Neuer Auftrag" else "Aufträge und Verlauf")
        if (head != summary.text) summary.text = head
        val note = error ?: if (work == null) call?.hint?.takeIf { it.isNotBlank() && it != head } else null
        idle.visibility = if (note == null) GONE else VISIBLE
        if (note != idle.text) idle.text = note.orEmpty()
        idle.setTextColor(if (error != null) pink else soft)
        if (previous == work && signal.initialized) return
        val old = previous
        previous = work
        val color = work?.tone?.color ?: green
        signal.show(work?.tone)
        words.visibility = if (work == null) GONE else VISIBLE
        summary.setTextColor(if (work == null) light else color)
        if (work == null) return
        title.text = if (call?.sending == true) context.callLabel(work.title) else work.title
        action.text = context.callLabel(work.action)
        action.setTextColor(color)
        actor.text = work.actor.takeIf(String::isNotBlank)?.let { "·  $it" }.orEmpty()
        if (isShown && old != null && ValueAnimator.areAnimatorsEnabled()) {
            val part = if (old.title == work.title) action else words
            part.animate().cancel()
            part.alpha = .56f
            part.translationY = context.dp(3).toFloat()
            part.animate().alpha(1f).translationY(0f).setDuration(180).start()
        }
    }
}

/** A time-based sweep denotes an active operation. It never implies percent complete. */
private class WorkSignal(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeWidth = resources.displayMetrics.density * 1.8f
    }
    private var tone: Tone? = null
    var initialized = false
        private set
    private var glyph: android.graphics.drawable.Drawable? = null

    fun show(next: Tone?) {
        if (initialized && next == tone) return
        initialized = true
        tone = next
        glyph = next?.takeIf { it != Tone.WORKING }?.let {
            context.getDrawable(it.icon)?.mutate()?.apply { setTint(it.color) }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val c = width * .5f
        val symbol = glyph
        if (symbol != null) {
            symbol.setBounds(0, 0, width, height)
            symbol.draw(canvas)
            return
        }
        val on = tone == Tone.WORKING
        paint.style = Paint.Style.FILL
        paint.color = if (on) lilac else green
        canvas.drawCircle(c, c, if (on) c * .21f else c * .38f, paint)
        if (on) {
            paint.style = Paint.Style.STROKE
            paint.alpha = 54
            canvas.drawCircle(c, c, c * .81f, paint)
            paint.alpha = 255
            val animate = isShown && windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled()
            val angle = if (animate) (SystemClock.uptimeMillis() % 1600) * .225f else 15f
            canvas.drawArc(c * .19f, c * .19f, c * 1.81f, c * 1.81f, angle, 116f, false, paint)
            if (animate) postInvalidateOnAnimation()
        }
    }
}
