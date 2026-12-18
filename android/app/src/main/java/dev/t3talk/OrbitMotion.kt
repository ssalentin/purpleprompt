package dev.t3talk

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Time-based envelopes. A status change only alters targets, never resets phase or geometry. */
internal class OrbitMotion {
    private var input = 0f
    private var output = 0f
    private var inAge = 1f
    private var outAge = 1f
    private var flow = .13f
    private var luminosity = .82f
    private var speech = 0f
    private var listening = 0f
    private var waiting = 0f
    private var low = 0f
    private var high = 0f
    var phase = 0f
        private set
    var mic = 0f
        private set
    var voice = 0f
        private set
    val energy get() = low
    val accent get() = (high - low).coerceIn(-.4f, .4f)
    val colorMix get() = speech
    val activity get() = listening
    val brightness get() = (luminosity + .17f * waiting * sin(phase * 2.5f)).coerceIn(.2f, 1f)
    val moving get() = flow > .008f || high > .003f || low > .003f

    fun level(value: Float, remote: Boolean) {
        val safe = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        if (remote) { output = safe; outAge = 0f }
        else { input = safe; inAge = 0f }
    }

    fun step(mode: Orbit.Mode, seconds: Float, animate: Boolean) {
        val dt = seconds.coerceIn(0f, .08f)
        fun follow(from: Float, target: Float, time: Float): Float =
            if (animate) from + (target - from) * (1f - exp(-dt / time)) else target
        val speaking = mode == Orbit.Mode.SPEAKING
        val active = speaking || mode == Orbit.Mode.LISTENING
        val connect = mode == Orbit.Mode.CONNECTING
        val muted = mode == Orbit.Mode.MUTED
        inAge += dt
        outAge += dt
        val inTarget = if (active && inAge < .115f && animate) input else 0f
        val outTarget = if (active && outAge < .115f && animate) output else 0f
        mic = follow(mic, inTarget, if (mic < inTarget) .035f else .135f)
        voice = follow(voice, outTarget, if (voice < outTarget) .047f else .19f)
        listening = follow(listening, if (active) 1f else 0f, .22f)
        speech = follow(speech, if (speaking) 1f else 0f, .26f)
        waiting = follow(waiting, if (connect) 1f else 0f, .23f)
        val level = max(mic, voice) + .14f * min(mic, voice)
        val breath = .13f + .06f * sin(phase * 6f) + .045f * sin(phase * 11f)
        val target = (level + speech * breath * (1f - voice)).coerceIn(0f, 1f)
        high = follow(high, target, .045f)
        low = follow(low, target, if (target > low) .087f else .21f)
        val pace = if (muted) 0f else .13f + .4f * listening + .39f * speech + waiting * .98f + low * 1.64f
        flow = follow(flow, pace, .23f)
        luminosity = follow(luminosity, when {
            muted -> .36f
            connect -> .63f
            active -> .94f + low * .06f
            else -> .82f
        }, .24f)
        if (animate) phase = (phase + dt * flow) % (20f * PI.toFloat())
    }
}
