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
    private val motion = OrbitMotion()
    // Only the full call screen has an aperture. Compact audio overlays stay lightweight.
    var frame: OrbitFrame? = null
    fun level(value: Float, remote: Boolean) { motion.level(value, remote) }

    private val lines = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = .86f
    }
    private fun palette(left: Long, center: Long, right: Long) =
        LinearGradient(-76f, 65f, 84f, -50f, intArrayOf(left.toInt(), center.toInt(), right.toInt()),
            floatArrayOf(0f, .48f, 1f), Shader.TileMode.CLAMP)
    private val ready = palette(0xff9570ed, 0xffe1d5ff, 0xffb590ff)
    private val listening = palette(0xff6543ff, 0xffe9d8ff, 0xffff98c6)
    private val speaking = palette(0xff994bfc, 0xffffe2fc, 0xffff7fb5)
    private val glow = Paint().apply {
        shader = RadialGradient(0f, 0f, 127f, 0x4ca349c4, Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }
    private val path = Path()
    private val phases = Array(6) { k -> FloatArray(144) { j -> (PI * 2 * k * j / 144).toFloat() } }
    private val s = Array(6) { k -> FloatArray(144) { j -> sin(phases[k][j]) } }
    private val c = Array(6) { k -> FloatArray(144) { j -> cos(phases[k][j]) } }
    private var last = 0L

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val now = SystemClock.uptimeMillis()
        // A newly attached view may already be in an active call (e.g. the compact overlay).
        val firstFrame = last == 0L
        val dt = if (firstFrame) 0f else min(now - last, 65L) * .001f
        last = now
        val animate = ValueAnimator.areAnimatorsEnabled() && isShown && windowVisibility == VISIBLE
        motion.step(mode, dt, animate && !firstFrame)
        val time = motion.phase
        val energy = motion.energy
        val attack = motion.accent
        val intensity = motion.brightness
        val voice = motion.colorMix
        val shape = .18f + .82f * motion.activity + .16f * voice
        lines.shader = when (mode) {
            Mode.SPEAKING -> speaking
            Mode.LISTENING -> listening
            else -> ready
        }
        val tiny = width < context.dp(100)
        val scale = min(width / 252f, height / 244f) *
            (1f + .022f * sin(time * 2f) + energy * .124f + .075f * attack)
        val curves = if (tiny) 25 else 60
        val stride = if (tiny) 2 else 1
        val edge = frame
        val blend = edge?.progress ?: 0f
        val unit = (edge?.density ?: 1f) / scale
        val audioWidth = (if (tiny) 1.65f else .86f) + energy * .28f
        val stroke = audioWidth * (1f - blend) + (.51f + .11f * energy) * unit * blend
        lines.strokeWidth = stroke
        lines.strokeJoin = Paint.Join.ROUND
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(scale, scale)
        if (blend < 1f) {
            glow.alpha = ((187 + 52 * energy + 14 * voice) * intensity * (1f - blend)).toInt()
            canvas.drawCircle(0f, 0f, 127f, glow)
        }
        for (i in 0 until curves) {
            val f = i.toFloat() / (curves - 1)
            val a = f * (3.1f + .6f * motion.mic) + time + attack * .53f
            val b = f * 3.6f - time * .8f
            val d = f * 2.7f + time * .7f + .9f * voice + .4f * motion.voice
            val x = f * 5 + time * .9f
            val y = f * 4 - time
            val ca = cos(a); val sa = sin(a)
            val cb = cos(b); val sb = sin(b)
            val cd = cos(d); val sd = sin(d)
            val cx = cos(x); val sx = sin(x)
            val cy = cos(y); val sy = sin(y)
            val stretchX = .94f + .08f * sy - .025f * energy
            val stretchY = .88f + .11f * cx + .045f * motion.mic
            val lift = 12f + 4.7f * energy + 2.5f * attack
            val ripple = 4f + 3.7f * motion.mic + 2.6f * motion.voice
            val sway = 8f + 2.4f * voice - 2f * motion.mic
            path.rewind()
            for (j in 0 until 144 step stride) {
                val crest = s[3][j] * ca + c[3][j] * sa
                val side = c[2][j] * cb + s[2][j] * sb
                val detail = c[5][j] * cd - s[5][j] * sd
                var px = 0f
                var py = 0f
                if (blend < 1f) {
                    val r = 77f + 12f * (f - .5f) + shape * (lift * crest + sway * side + ripple * detail)
                    px = c[1][j] * r * (1f + shape * (stretchX - 1f)) + 10 * shape * (sx * c[2][j] + cx * s[2][j])
                    py = s[1][j] * r * (1f + shape * (stretchY - 1f)) + 10 * shape * (sy * c[3][j] + cy * s[3][j])
                }
                if (edge != null && blend > 0f) {
                    // Reuse the same harmonics and envelope along the outward normal.
                    // Speech lifts the filaments without shifting or covering the image.
                    val wave = .5f + .25f * crest + .17f * side + .08f * detail
                    val offset = unit * (.9f + 6.4f * f + (8.5f + 2.8f * energy + attack) * wave)
                    px += blend * (edge.x[j] / scale + edge.nx[j] * offset - px)
                    py += blend * (edge.y[j] / scale + edge.ny[j] * offset - py)
                }
                if (j == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            path.close()
            // Layer a faint halo behind a few strands. Avoid a full-screen blur on the GL preview.
            if (blend > 0f && i % 8 == 3) {
                lines.alpha = (11f * intensity * blend).toInt()
                lines.strokeWidth = 6f * unit
                canvas.drawPath(path, lines)
                lines.strokeWidth = stroke
            }
            lines.alpha = ((.25f + abs(f - .5f) * .8f) * intensity * (255f - 35f * blend)).toInt()
            canvas.drawPath(path, lines)
        }
        canvas.restore()
        if (animate && motion.moving) {
            if (mode == Mode.STILL) postInvalidateDelayed(48)
            else if (tiny) postInvalidateDelayed(19)
            else postInvalidateOnAnimation()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) invalidate()
    }
}
