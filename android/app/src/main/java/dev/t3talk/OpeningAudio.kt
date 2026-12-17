package dev.t3talk

import kotlin.math.abs

/**
 * One call's mono PCM16 lead-in. WebRTC consumes exactly ten milliseconds per callback.
 * Until session.started it gets silence. After that, keep the same clocks and packet
 * cadence, using short waveform-matched overlaps only while catching up with live audio.
 * All access, including discard on a UI-thread mute, is serialized by the capture gate.
 */
internal class OpeningAudio(private val frame: Int) {
    // At 48 kHz start with 192 KiB. Only slow joins grow this, bounded by the join timeout.
    private var pcm = ShortArray(frame * 200)
    private var head = 0
    var pending = 0
        private set
    private var sound = false
    private var countdown = 0
    private var quiet = 0

    /** Returns false on an overlong join. Never silently replace the beginning of a request. */
    fun capture(bytes: ByteArray, live: Boolean): Boolean {
        if (live && !sound) {
            clear()
            return true
        }
        if (pending + frame > pcm.size) {
            if (pcm.size >= frame * 3600) return false
            val larger = ShortArray(minOf(frame * 3600, pcm.size * 2))
            for (i in 0 until pending) larger[i] = sample(i)
            pcm.fill(0)
            pcm = larger
            head = 0
        }
        var tail = index(pending)
        var energy = 0L
        for (i in 0 until frame) {
            val value = (bytes[2 * i].toInt() and 255) or (bytes[2 * i + 1].toInt() shl 8)
            pcm[tail] = value.toShort()
            if (++tail == pcm.size) tail = 0
            if (!sound) energy += value * value
        }
        pending += frame
        if (!live) {
            // Keep consonants just before the first sound. Constant road noise is retained.
            if (energy > 64L * 64 * frame) sound = true
            if (!sound && pending > 16 * frame) drop(frame)
            bytes.fill(0)
            return true
        }

        // Skip excess silence between words. Preserve 100 ms within a turn. At the end
        // live silence itself continues the pause, so no artificial VAD delay is needed.
        if (isQuiet()) {
            quiet++
            if (quiet >= 10) {
                while (pending >= frame * 2 && isQuiet()) drop(frame)
                if (pending < frame * 2 && isQuiet(pending)) {
                    bytes.fill(0)
                    clear()
                    return true
                }
            }
        } else quiet = 0

        // Once every five frames overlap two nearby cycles, preserving pitch. At most
        // 12 ms are removed per 50 ms, never a jump in the RTP or capture timestamps.
        val shift = if (countdown-- <= 0 && pending > frame) {
            countdown = 4
            bestMatch(minOf(pending - frame, frame * 6 / 5))
        } else 0
        for (i in 0 until frame) {
            val a = sample(i).toInt()
            val v = if (shift == 0) a else a + ((sample(i + shift) - a) * (i + 1)) / frame
            bytes[2 * i] = v.toByte()
            bytes[2 * i + 1] = (v shr 8).toByte()
        }
        drop(frame + shift)
        return true
    }

    private fun bestMatch(maximum: Int): Int {
        if (maximum < frame / 3) return maximum
        val minimum = minOf(frame * 2 / 3, maximum)
        val stride = maxOf(1, frame / 65)
        var best = maximum
        var cost = Long.MAX_VALUE
        fun consider(shift: Int) {
            var sum = 0L
            var i = 0
            while (i < frame) {
                val d = sample(i + shift) - sample(i)
                sum += d.toLong() * d
                if (sum >= cost) return
                i += stride
            }
            best = shift
            cost = sum
        }
        for (shift in maximum downTo minimum step stride) consider(shift)
        for (shift in maxOf(1, best - stride + 1)..minOf(maximum, best + stride - 1)) consider(shift)
        return best
    }

    private fun isQuiet(count: Int = frame): Boolean {
        for (i in 0 until count) if (abs(sample(i).toInt()) > 120) return false
        return true
    }

    private fun index(offset: Int): Int {
        val i = head + offset
        return if (i >= pcm.size) i - pcm.size else i
    }

    private fun sample(offset: Int) = pcm[index(offset)]

    private fun drop(count: Int) {
        val end = head + count
        pcm.fill(0, head, minOf(end, pcm.size))
        if (end > pcm.size) pcm.fill(0, 0, end - pcm.size)
        head = index(count)
        pending -= count
    }

    fun clear() {
        drop(pending)
        sound = false
        countdown = 0
        quiet = 0
    }
}
