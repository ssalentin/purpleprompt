package dev.t3talk

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** A field of closed curves with independent phase and radius. No audio samples are retained. */
internal class Orbit(context: Context) : View(context) {
    enum class Mode { STILL, CONNECTING, LISTENING, SPEAKING, MUTED }
    var mode = Mode.STILL
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    var amplitude = 0f
        set(value) { field = value.coerceIn(0f, 1f) }

    private val lines = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = .86f
        shader = LinearGradient(-76f, 85f, 84f, -70f, intArrayOf(
            0xff9d87ff.toInt(), 0xffdec3ff.toInt(), 0xffff89bc.toInt(),
        ), floatArrayOf(0f, .45f, 1f), Shader.TileMode.CLAMP)
    }
    private val glow = Paint().apply {
        shader = RadialGradient(0f, 0f, 127f, 0x4ca349c4, Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }
    private val path = Path()
    private val phases = Array(6) { k -> FloatArray(144) { j -> (PI * 2 * k * j / 144).toFloat() } }
    private val s = Array(6) { k -> FloatArray(144) { j -> sin(phases[k][j]) } }
    private val c = Array(6) { k -> FloatArray(144) { j -> cos(phases[k][j]) } }
    private var time = 0f
    private var level = 0f
    private var last = 0L

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val now = SystemClock.uptimeMillis()
        val dt = if (last == 0L) 0f else min(now - last, 65L) * .001f
        last = now
        val animate = ValueAnimator.areAnimatorsEnabled() && isShown && windowVisibility == VISIBLE
        level += (amplitude - level) * .32f
        amplitude *= .82f
        val intensity = when (mode) {
            Mode.STILL -> .82f
            Mode.MUTED -> .38f
            Mode.CONNECTING -> .6f + .3f * sin(time * 2.5f)
            else -> 1f
        }
        val speed = when (mode) {
            Mode.MUTED -> 0f
            Mode.STILL -> .13f
            Mode.CONNECTING -> 1.4f
            Mode.LISTENING -> .56f + level * 1.6f
            Mode.SPEAKING -> 1.1f
        }
        if (animate) time = (time + dt * speed) % (PI.toFloat() * 20f)
        val energy = if (mode == Mode.LISTENING) level else if (mode == Mode.SPEAKING)
            .32f + .18f * sin(time * 6f) + .1f * sin(time * 14f) else 0f
        val scale = min(width / 252f, height / 244f) * (1f + .025f * sin(time * 2f) + energy * .10f)
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(scale, scale)
        glow.alpha = (215 * intensity).toInt()
        canvas.drawCircle(0f, 0f, 127f, glow)
        for (i in 0 until 60) {
            val f = i / 59f
            val a = f * 3.1f + time
            val b = f * 3.6f - time * .8f
            val d = f * 2.7f + time * .7f
            val x = f * 5 + time * .9f
            val y = f * 4 - time
            val ca = cos(a); val sa = sin(a)
            val cb = cos(b); val sb = sin(b)
            val cd = cos(d); val sd = sin(d)
            val cx = cos(x); val sx = sin(x)
            val cy = cos(y); val sy = sin(y)
            val stretchX = .94f + .08f * sy
            val stretchY = .88f + .11f * cx
            path.rewind()
            for (j in 0 until 144) {
                val r = 77f + (12 + 6 * energy) * (s[3][j] * ca + c[3][j] * sa) +
                    8 * (c[2][j] * cb + s[2][j] * sb) + 4 * (c[5][j] * cd - s[5][j] * sd)
                val px = c[1][j] * r * stretchX + 10 * (sx * c[2][j] + cx * s[2][j])
                val py = s[1][j] * r * stretchY + 10 * (sy * c[3][j] + cy * s[3][j])
                if (j == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            path.close()
            lines.alpha = ((.25f + abs(f - .5f) * .8f) * intensity * 255).toInt()
            canvas.drawPath(path, lines)
        }
        canvas.restore()
        if (animate && speed > 0) postInvalidateDelayed(if (mode == Mode.STILL) 65L else 30L)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) invalidate()
    }
}
