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
        val jpeg = boundedCameraJpeg(checkNotNull(nv21), width, height) { bytes, w, h, quality, output ->
            YuvImage(bytes, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, output)
        }
        return CameraStill(jpeg, colors)
    }
}

/** Keep all available detail in normal light. If sensor noise defeats even the lowest
 * quality, average adjacent samples once instead of discarding the check. This affects
 * the isolated still only, never the preview or the WebRTC sender. */
internal fun boundedCameraJpeg(
    source: ByteArray, width: Int, height: Int,
    compress: (ByteArray, Int, Int, Int, ByteArrayOutputStream) -> Boolean,
): ByteArray {
    val output = ByteArrayOutputStream()
    fun attempt(bytes: ByteArray, w: Int, h: Int): ByteArray? {
        for (quality in intArrayOf(92, 83, 70, 55)) {
            output.reset()
            if (compress(bytes, w, h, quality, output) && output.size() in 1..512 * 1024)
                return output.toByteArray()
        }
        return null
    }
    attempt(source, width, height)?.let { return it }
    val w = width / 2 and -2
    val h = height / 2 and -2
    require(w > 0 && h > 0)
    val smaller = ByteArray(w * h * 3 / 2)
    fun value(i: Int) = source[i].toInt() and 255
    fun mean(i: Int, step: Int) = ((value(i) + value(i + step) + value(i + width) +
        value(i + width + step) + 2) / 4).toByte()
    for (row in 0 until h) for (col in 0 until w)
        smaller[row * w + col] = mean(2 * (row * width + col), 1)
    // Keep interleaved V and U independent. Each channel has half the luma resolution.
    for (row in 0 until h / 2) for (col in 0 until w step 2) {
        val i = width * height + 2 * (row * width + col)
        val out = w * h + row * w + col
        smaller[out] = mean(i, 2)
        smaller[out + 1] = mean(i + 1, 2)
    }
    return checkNotNull(attempt(smaller, w, h)) { "Camera frame exceeds the service limit" }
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
