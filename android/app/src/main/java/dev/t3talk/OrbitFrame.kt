package dev.t3talk

import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import kotlin.math.min

/**
 * One set of geometry shared by the preview opening and the voice curves around it.
 * Sample the perimeter clockwise from 3 o'clock, just like the closed audio curves.
 * Coordinates are centered on the stage. Only a layout change resamples the contour.
 */
internal class OrbitFrame(val density: Float, val verticalInset: Int) {
    val inset = (18f * density + .5f).toInt()
    val x = FloatArray(144)
    val y = FloatArray(144)
    val nx = FloatArray(144)
    val ny = FloatArray(144)
    private var w = 0f
    private var h = 0f
    private var radius = 0f
    private val bounds = RectF()
    val aperture = Path()
    var progress = 0f
        private set

    fun resize(width: Int, height: Int) {
        w = (width / 2f - inset).coerceAtLeast(1f)
        h = (height / 2f - verticalInset).coerceAtLeast(1f)
        radius = min(32f * density, min(w, h) * .5f)
        val r = radius
        val outline = Path().apply {
            moveTo(w, 0f)
            lineTo(w, h - r)
            arcTo(w - 2*r, h - 2*r, w, h, 0f, 90f, false)
            lineTo(-w + r, h)
            arcTo(-w, h - 2*r, -w + 2*r, h, 90f, 90f, false)
            lineTo(-w, -h + r)
            arcTo(-w, -h, -w + 2*r, -h + 2*r, 180f, 90f, false)
            lineTo(w - r, -h)
            arcTo(w - 2*r, -h, w, -h + 2*r, 270f, 90f, false)
            close()
        }
        val measure = PathMeasure(outline, true)
        val pos = FloatArray(2)
        val tan = FloatArray(2)
        val step = measure.length / x.size
        for (i in x.indices) {
            measure.getPosTan(i * step, pos, tan)
            x[i] = pos[0]
            y[i] = pos[1]
            nx[i] = tan[1]
            ny[i] = -tan[0]
        }
        reveal(progress)
    }

    /** Open as a circle inside the vortex, then ease into the final rounded rectangle. */
    fun reveal(amount: Float) {
        progress = amount.coerceIn(0f, 1f)
        val t = progress
        val center = min(w, h) * .46f
        val iris = center * (1f - (1f - t) * (1f - t) * (1f - t))
        val halfWidth = iris + (w - iris) * t
        val halfHeight = iris + (h - iris) * t
        val corner = min(halfWidth, halfHeight) * (1f - t) + radius * t
        bounds.set(w + inset - halfWidth, h + verticalInset - halfHeight, w + inset + halfWidth, h + verticalInset + halfHeight)
        aperture.rewind()
        aperture.addRoundRect(bounds, corner, corner, Path.Direction.CW)
    }
}
