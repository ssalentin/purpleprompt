package dev.t3talk

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** One unmirrored, upright JPEG, made in memory only for an explicit image check. */
internal fun cameraJpeg(sample: VideoFrame): CameraStill {
    val width = sample.rotatedWidth
    val height = sample.rotatedHeight
    require(width in 2..1280 && height in 2..1280 && width % 2 == 0 && height % 2 == 0)
    val pixels = width * height
    val i420 = ByteBuffer.allocateDirect(pixels * 3 / 2)
    val input = checkNotNull(sample.buffer.toI420())
    try {
        YuvHelper.I420Rotate(input.dataY, input.strideY, input.dataU, input.strideU, input.dataV,
            input.strideV, i420, input.width, input.height, sample.rotation)
    } finally {
        input.release()
    }
    val nv21 = rotatedNv21(i420, pixels)
    val jpeg = ByteArrayOutputStream()
    check(YuvImage(nv21, ImageFormat.NV21, width, height, null)
        .compressToJpeg(Rect(0, 0, width, height), 80, jpeg))
    require(jpeg.size() <= 512 * 1024)
    val grid = IntArray(12 * 12 * 3)
    var index = 0
    for (row in 0 until 12) for (col in 0 until 12) {
        val x = (2 * col + 1) * width / 24
        val y = (2 * row + 1) * height / 24
        val uv = pixels + y / 2 * width + (x and -2)
        grid[index++] = nv21[y * width + x].toInt() and 255
        grid[index++] = nv21[uv].toInt() and 255
        grid[index++] = nv21[uv + 1].toInt() and 255
    }
    return CameraStill(jpeg.toByteArray(), grid)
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
