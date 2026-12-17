package dev.t3talk

import kotlin.math.max
import kotlin.math.sqrt

/** One instance per direction on its WebRTC audio thread. No sample buffers are retained. */
internal class VoiceEnergy {
    private var last = -1L
    private var sum = 0.0
    private var samples = 0
    private var noise = .0025
    @Volatile var testRms = 0.0
        private set

    fun push(pcm16: ByteArray, now: Long): Float? {
        // Playout and capture use native signed 16-bit PCM on Android.
        for (i in 0 until pcm16.size - 1 step 4) {
            val value = ((pcm16[i].toInt() and 255) or (pcm16[i + 1].toInt() shl 8)) / 32768.0
            sum += value * value
            samples++
        }
        if (samples == 0 || last >= 0L && now - last < 27L) return null
        last = now
        val rms = sqrt(sum / samples)
        if (BuildConfig.TEST_TONE) testRms = rms
        sum = 0.0
        samples = 0
        // Track the quiet floor slowly. Reserve headroom for syllables over constant road noise.
        noise += (rms.coerceIn(.0018, .024) - noise) * if (rms < noise) .13 else .012
        return sqrt(max(0.0, rms - noise * 1.4) * 8.0).coerceAtMost(1.0).toFloat()
    }
}
