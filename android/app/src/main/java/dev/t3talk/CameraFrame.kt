package dev.t3talk

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.max

/** Compare only a small local thumbnail. Read the larger texture only for an actual check. */
internal fun cameraSample(sample: VideoFrame, includeImage: Boolean): CameraPixels {
    val small = sample.upright(64, 64)
    val colors = IntArray(32 * 32 * 3)
    var index = 0
    for (row in 0 until 32) for (col in 0 until 32) {
        val y = 128 * row + 2 * col
        val uv = 4096 + 64 * row + 2 * col
        fun value(i: Int) = small[i].toInt() and 255
        colors[index++] = (value(y) + value(y + 1) + value(y + 64) + value(y + 65)) / 4
        colors[index++] = value(uv)
        colors[index++] = value(uv + 1)
    }
    if (!includeImage) return CameraPixels(colors)
    val (w, h) = frameDimensions(sample.buffer.width, sample.buffer.height)
    val nv21 = sample.upright(w, h)
    val rotated = sample.rotation % 180 != 0
    val width = if (rotated) h else w
    val height = if (rotated) w else h
    return CameraPixels(colors, nv21, width, height)
}

/** The native texture has been released before JPEG compression runs on a worker. */
internal class CameraPixels(
    val colors: IntArray, private val nv21: ByteArray? = null,
    private val width: Int = 0, private val height: Int = 0,
) {
    fun encode(): CameraStill {
        val image = YuvImage(checkNotNull(nv21), ImageFormat.NV21, width, height, null)
        val rect = Rect(0, 0, width, height)
        val jpeg = ByteArrayOutputStream()
        for (quality in intArrayOf(92, 83, 70, 55)) {
            jpeg.reset()
            check(image.compressToJpeg(rect, quality, jpeg))
            if (jpeg.size() <= 512 * 1024) return CameraStill(jpeg.toByteArray(), colors)
        }
        error("Camera frame exceeds the service limit")
    }
}

/** Fit both axes within the service limit, preserving aspect ratio and 4:2:0 alignment. */
internal fun frameDimensions(width: Int, height: Int): Pair<Int, Int> {
    require(width >= 2 && height >= 2)
    val longest = max(1280, max(width, height))
    fun scale(edge: Int) = (edge * 1280 / longest and -2).coerceAtLeast(2)
    return scale(width) to scale(height)
}

private fun VideoFrame.upright(width: Int, height: Int): ByteArray {
    val pixels = width * height
    val i420 = ByteBuffer.allocateDirect(pixels * 3 / 2)
    val scaled = buffer.cropAndScale(0, 0, buffer.width, buffer.height, width, height)
    try {
        val input = checkNotNull(scaled.toI420())
        try {
            YuvHelper.I420Rotate(input.dataY, input.strideY, input.dataU, input.strideU, input.dataV,
                input.strideV, i420, input.width, input.height, rotation)
        } finally { input.release() }
    } finally { scaled.release() }
    return rotatedNv21(i420, pixels)
}

/** I420Rotate leaves the output positioned at the V plane. Read Y from the start. */
internal fun rotatedNv21(i420: ByteBuffer, pixels: Int): ByteArray {
    val planes = i420.duplicate().apply { rewind() }
    val nv21 = ByteArray(pixels * 3 / 2)
    planes.get(nv21, 0, pixels)
    for (i in 0 until pixels / 4) {
        nv21[pixels + i * 2] = planes[pixels + pixels / 4 + i]
        nv21[pixels + i * 2 + 1] = planes[pixels + i]
    }
    return nv21
}
