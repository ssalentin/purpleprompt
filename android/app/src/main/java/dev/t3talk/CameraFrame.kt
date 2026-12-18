package dev.t3talk

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** One unmirrored, upright JPEG, made in memory only for an explicit image check. */
internal fun cameraJpeg(sample: VideoFrame): ByteArray {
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
    val nv21 = ByteArray(i420.capacity())
    i420.get(nv21, 0, pixels)
    for (i in 0 until pixels / 4) {
        nv21[pixels + i * 2] = i420[pixels + pixels / 4 + i]
        nv21[pixels + i * 2 + 1] = i420[pixels + i]
    }
    val jpeg = ByteArrayOutputStream()
    check(YuvImage(nv21, ImageFormat.NV21, width, height, null)
        .compressToJpeg(Rect(0, 0, width, height), 80, jpeg))
    require(jpeg.size() <= 512 * 1024)
    return jpeg.toByteArray()
}
