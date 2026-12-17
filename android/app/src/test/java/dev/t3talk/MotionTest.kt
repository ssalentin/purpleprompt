package dev.t3talk

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class MotionTest {
    private fun tone(amplitude: Double) = ByteArray(960).also { pcm ->
        for (i in 0 until 480) {
            val v = (sin(i * .072) * amplitude * 32767).toInt()
            pcm[2 * i] = v.toByte()
            pcm[2 * i + 1] = (v shr 8).toByte()
        }
    }

    @Test fun speechIsVisibleAboveQuietAndRoomNoise() {
        val sensor = VoiceEnergy()
        val silence = ByteArray(960)
        val room = tone(.009)
        repeat(150) { sensor.push(room, it * 30L) }
        val floor = sensor.push(room, 5000)!!
        val soft = sensor.push(tone(.029), 5030)!!
        val loud = sensor.push(tone(.14), 5060)!!
        assertTrue(floor < .09f && soft > floor + .20f && loud > soft + .24f)
        assertNull(sensor.push(silence, 5065))
        assertEquals(0f, sensor.push(silence, 5100)!!, 0f)
        assertNull(sensor.push(ByteArray(1), 5150))
    }

    @Test fun newStateNeverRestartsTheShapeAndEnvelopesDecayInRealTime() {
        val m = OrbitMotion()
        repeat(90) { m.step(Orbit.Mode.LISTENING, 1f/60, true) }
        val still = m.phase
        repeat(15) { m.level(.85f, false); m.step(Orbit.Mode.LISTENING, 1f/60, true) }
        assertTrue(m.energy > .53f)
        val start = m.phase
        val energy = m.energy
        m.step(Orbit.Mode.SPEAKING, 0f, true)
        assertEquals(start, m.phase, 0f)
        assertEquals(energy, m.energy, 0f)
        assertTrue(start > still)
        var peakDelta = 0f
        var prev = energy
        repeat(85) {
            m.level(if (it < 34) .78f else 0f, true)
            m.step(if (it < 38) Orbit.Mode.SPEAKING else Orbit.Mode.LISTENING, 1f/60, true)
            peakDelta = maxOf(peakDelta, abs(m.energy - prev))
            prev = m.energy
            if (it == 4) {
                assertTrue("Both people can speak at once", m.mic > .3f && m.voice > .3f)
                assertTrue(m.colorMix in .01f.. .45f)
            }
        }
        assertTrue(peakDelta < .1f)
        assertTrue(m.energy < .115f)
        repeat(120) { m.step(Orbit.Mode.MUTED, 1f/60, true) }
        assertFalse(m.moving)
        assertTrue(m.brightness < .39f)
    }

    @Test fun differentPanelRefreshRatesDoNotChangeTheTempo() {
        fun sample(hz: Int): OrbitMotion {
            val motion = OrbitMotion()
            repeat(2 * hz) {
                motion.level(if (it < hz) .74f else 0f, false)
                motion.step(Orbit.Mode.LISTENING, 1f/hz, true)
            }
            return motion
        }
        val slow = sample(30)
        val fast = sample(120)
        assertEquals(slow.energy, fast.energy, .015f)
        assertEquals(slow.phase, fast.phase, .08f)
        val phase = fast.phase
        fast.level(Float.NaN, false)
        fast.step(Orbit.Mode.SPEAKING, .02f, false)
        assertEquals(phase, fast.phase, 0f)
        assertTrue(fast.energy.isFinite())
    }
}
