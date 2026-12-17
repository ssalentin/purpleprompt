package dev.t3talk

import android.os.SystemClock

/** Local emulator timing only. No audio, identities, request data, logs, network or disk. */
internal object VoiceTiming {
    private var invoked = 0L
    private var start = 0L
    private val stages = linkedMapOf<String, Long>()
    fun assistant() {
        if (BuildConfig.TEST_TONE) invoked = SystemClock.elapsedRealtime()
    }
    fun begin() {
        if (!BuildConfig.TEST_TONE) return
        val now = SystemClock.elapsedRealtime()
        start = if (invoked > 0 && now - invoked in 0..15_000) invoked else now
        invoked = 0
        synchronized(stages) {
            stages.clear()
            stages["request"] = now - start
        }
    }
    fun mark(stage: String) {
        if (BuildConfig.TEST_TONE) synchronized(stages) {
            stages.putIfAbsent(stage, SystemClock.elapsedRealtime() - start)
        }
    }
    fun report() = synchronized(stages) { stages.entries.joinToString(" ") { it.key + "=" + it.value } }
}
