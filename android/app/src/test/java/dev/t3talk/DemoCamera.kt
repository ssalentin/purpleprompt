package dev.t3talk

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import org.webrtc.VideoSink

/** Deterministic preview for the Android UI tests. No camera, microphone or network. */
internal class DemoCamera : CameraPort {
    override var requested = false
    override var available = true
    override var lenses = setOf(Lens.FRONT, Lens.BACK)
    var started: Lens? = null
    var starts = 0
    var ready = true
    var render: (() -> Unit) -> Unit = { it() }
    var callback: ((Boolean) -> Unit)? = null
    override fun start(lens: Lens, preview: VideoSink, state: (Boolean) -> Unit) {
        starts++
        started = lens
        callback = state
        if (ready) state(true)
    }
    var flash = true
    var lit = false
    var lightResult: (Boolean, (Boolean) -> Unit) -> Unit = { on, done -> lit = on; done(true) }
    override val hasTorch get() = started == Lens.BACK && flash
    override fun torch(enabled: Boolean, done: (Boolean) -> Unit) = lightResult(enabled, done)
    override fun stop() { started = null; lit = false }
    var color = 50
    var frames = 0
    var images = 0
    var noFrames = false
    override fun frame(includeImage: Boolean, receive: (CameraStill?) -> Unit) {
        frames++
        if (noFrames) return
        val image = if (includeImage) { images++; byteArrayOf(1, 2, 3) } else null
        receive(CameraStill(image, IntArray(12) { color }))
    }
    override fun preview(context: Context, lens: Lens): CameraPreview {
        val chart = object : View(context) {
            private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                val scale = width / 360f
                canvas.translate(width / 2f, height / 2f)
                canvas.scale(scale, scale)
                canvas.drawColor(0xff81b1a2.toInt())
                canvas.rotate(-8f)
                brush.color = 0x3000231b
                canvas.drawRoundRect(-120f, -69f, 130f, 86f, 6f, 6f, brush)
                brush.color = 0xfffff8e6.toInt()
                canvas.drawRoundRect(-125f, -76f, 125f, 79f, 6f, 6f, brush)
                brush.color = 0xffc15637.toInt()
                canvas.drawCircle(-89f, -47f, 6f, brush)
                brush.color = 0xff293a3b.toInt()
                brush.typeface = Typeface.create("sans", Typeface.BOLD)
                brush.textSize = 12f
                canvas.drawText(context.ui("TESTBILD", "TEST CARD"), -76f, -43f, brush)
                brush.textSize = 78f
                brush.textAlign = Paint.Align.CENTER
                canvas.drawText("7248", 0f, 42f, brush)
                brush.textAlign = Paint.Align.LEFT
            }
        }
        return CameraPreview(chart, VideoSink {}, {}, render)
    }
}
