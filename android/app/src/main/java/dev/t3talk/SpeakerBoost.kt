package dev.t3talk

import dev.t3talk.audio.AudioRoutePolicy
import kotlin.math.pow

/** Linear gain on the incoming WebRTC track, before Android's own call volume. */
internal enum class SpeakerBoost(val db: Int, val title: String, val detail: String) {
    OFF(0, "Aus", "Originalpegel"),
    MEDIUM(3, "+3 dB", "Etwas lauter"),
    HIGH(6, "+6 dB", "Für leise Stimmen und laute Umgebungen");

    private val multiplier = 10.0.pow(db / 20.0)
    fun gain(route: String): Double = if (route == AudioRoutePolicy.LABEL_SPEAKER) multiplier else 1.0

    companion object {
        fun fromDb(db: Int) = entries.firstOrNull { it.db == db } ?: OFF
    }
}
