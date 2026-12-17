package dev.t3talk

/** Playout can trail the model's transcript by several seconds. Drain the actual receiver. */
internal class Farewell(private val started: Long, alreadySpeaking: Boolean) {
    enum class Action { WAIT, PROMPT, FINISH }
    private var lastAudio = if (alreadySpeaking) started else -1L
    private var lastWords = if (alreadySpeaking) started else -1L
    private var prompted = false
    private var listeningSince = started

    fun audio(now: Long) { lastAudio = now }
    fun words(now: Long) { lastWords = now }

    fun resume(now: Long) {
        // Navigation took precedence. Ask once more only if the previous reply was inaudible.
        listeningSince = now
        prompted = false
        lastAudio = -1L
        lastWords = -1L
    }

    fun tick(now: Long, suspended: Boolean): Action {
        // Bound dead sessions even if a remote sends continuous noise or focus never returns.
        if (now - started >= 15_000) return Action.FINISH
        if (suspended) return Action.WAIT
        val age = now - listeningSince
        val quiet = now - maxOf(lastAudio, lastWords)
        if (lastAudio >= 0 && age >= 1100 && quiet >= 900) return Action.FINISH
        if (lastAudio < 0 && age >= 5200 && (lastWords < 0 || quiet >= 2000)) return Action.FINISH
        if (!prompted && lastAudio < 0 && lastWords < 0 && age >= 650) {
            prompted = true
            return Action.PROMPT
        }
        return Action.WAIT
    }
}
