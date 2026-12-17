package dev.t3talk

import android.os.SystemClock

/** Local emulator timing only. No audio, identities, request data, logs, network or disk. */
internal object VoiceTiming {
    private var invoked = 0L
    private var start = 0L
    private val stages = linkedMapOf<String, Long>()
    @Volatile var armProbe = false
    @Volatile var probe = false
    // Armed by dumpsys only in the instrumented build, on a separate delayed test call.
    fun inject(block: Int, bytes: ByteArray) {
        if (!BuildConfig.TEST_TONE) return
        val frequency = when (block) {
            in 3..21 -> 760
            in 28..46 -> 1180
            else -> 0
        }
        for (i in 0 until bytes.size / 2) {
            val value = (6000 * kotlin.math.sin(2 * Math.PI * frequency *
                (block + 2.0 * i / bytes.size) / 100)).toInt()
            bytes[2 * i] = value.toByte()
            bytes[2 * i + 1] = (value shr 8).toByte()
        }
    }
    fun assistant() {
        if (BuildConfig.TEST_TONE) invoked = SystemClock.elapsedRealtime()
    }
    fun begin() {
        if (!BuildConfig.TEST_TONE) return
        probe = armProbe
        armProbe = false
        val now = SystemClock.elapsedRealtime()
        start = if (invoked > 0 && now - invoked in 0..15_000) invoked else now
        invoked = 0
        synchronized(stages) {
            stages.clear()
            stages["request"] = now - start
        }
    }
    fun mark(stage: String) {
        if (BuildConfig.TEST_TONE && start > 0) synchronized(stages) {
            stages.putIfAbsent(stage, SystemClock.elapsedRealtime() - start)
        }
    }
    fun report() = synchronized(stages) { stages.entries.joinToString(" ") { it.key + "=" + it.value } }
}
