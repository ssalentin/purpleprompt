package dev.t3talk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import java.io.File

/**
 * Offline storyboard. Use rendered Android views, the real two-way audio meter and a fake job
 * lifecycle. Never instantiate the network, microphone or any of the user's services.
 * See docs/testing.md for the synthetic mono 24 kHz test inputs.
 */
internal fun recordDemo(activity: MainActivity, root: View, call: LiveCall, job: Job) {
    val n = 30 // frames per second
    val output = File(if (activity.english) "build/demo-frames-en" else "build/demo-frames").apply { mkdirs() }
    val screen = activity.findViewById<ViewGroup>(android.R.id.content)
    val map = FrameLayout(activity)
    val bar = CompactBar(activity, { _, _ -> }, {})
    map.addView(DemoRoute(activity), FrameLayout.LayoutParams(WIDE, WIDE))
    map.addView(bar, FrameLayout.LayoutParams(activity.barWidth(), WRAP,
        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = activity.dp(92) })
    screen.addView(map, ViewGroup.LayoutParams(WIDE, WIDE))
    val width = root.resources.displayMetrics.widthPixels
    val height = root.resources.displayMetrics.heightPixels
    fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
    val surface = Bitmap.createBitmap(576, 1248, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(surface).apply { scale(576f / width, 1248f / height) }
    val near = VoiceEnergy()
    val far = VoiceEnergy()
    val mic = ByteArray(14 * 48000)
    val voice = ByteArray(mic.size)
    fun place(name: String, frame: Int, into: ByteArray) {
        val audio = File("build/demo-input/$name.pcm").readBytes()
        require(audio.isNotEmpty() && audio.size % 2 == 0)
        val start = frame * 48000 / n
        audio.copyInto(into, start, 0, minOf(audio.size, into.size - start))
    }
    place("start", 12, mic)
    place("confirm", 98, voice)
    place("status", 246, mic)
    place("done", 316, voice)
    var key: ConversationJobs.Key? = null
    try {
        for (frame in 0 until 14 * n) {
            val ms = 1000L * frame / n
            val start = frame * 48000 / n
            val end = start + 48000 / n
            when (frame) {
                89 -> {
                    val dispatch = Dispatch(job.id, job.runId, "Gestartet", true, job.projectId)
                    key = call.jobs.accepted(dispatch, job.title, Selection(job.projectId, null))
                    call.jobs.observed(key, job)
                    Talk.notifyUi()
                }
                189 -> call.navigation(true)
                239 -> call.navigation(false)
                310 -> {
                    call.jobs.observed(checkNotNull(key), job.copy(status = "completed"))
                    Talk.notifyUi()
                }
            }
            near.push(mic.copyOfRange(start, end), ms)?.let(call::level)
            far.push(voice.copyOfRange(start, end), ms)?.let(call::playback)
            // Vsync may also advance Robolectric's clock. Anchor to the start of the call.
            val next = call.began + (frame + 1L) * 1000 / n
            advance((next - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            // Expose the frames of the simulated app switch. These two Android views are
            // separate windows in the actual app, where Android controls this transition.
            val progress = minOf((frame - 165) / 14f, (311 - frame) / 14f).coerceIn(0f, 1f)
            val ease = progress * progress * (3 - 2 * progress)
            fun render(view: View) {
                view.measure(exact(width), exact(height))
                view.layout(0, 0, width, height)
                view.draw(canvas)
            }
            render(root)
            if (ease > 0) {
                canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (255 * ease).toInt())
                canvas.translate(0f, height * .047f * (1f - ease))
                render(map)
                canvas.restore()
            }
            File(output, frame.toString().padStart(3, '0') + ".png").outputStream().use {
                check(surface.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        check(call.jobs.summary == "1 fertig")
        check(SystemClock.elapsedRealtime() - call.began in 14000L..14100L)
    } finally {
        screen.removeView(map)
        surface.recycle()
    }
}
