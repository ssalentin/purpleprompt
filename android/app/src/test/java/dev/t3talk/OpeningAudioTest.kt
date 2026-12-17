package dev.t3talk

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.*

class OpeningAudioTest {
    private fun samples(rate: Int, block: Int, hz: Int = 0, volume: Int = 8000): ByteArray {
        val n = rate / 100
        val out = ByteArray(2 * n)
        repeat(n) { i ->
            val x = (volume * sin((i + n * block) * (2 * PI * hz / rate))).toInt()
            out[2 * i] = x.toByte()
            out[2 * i + 1] = (x shr 8).toByte()
        }
        return out
    }

    private fun frequency(bytes: ByteArray): Int {
        var count = 0
        var prev = 0
        for (i in bytes.indices step 2) {
            val value = (bytes[i].toInt() and 255) or (bytes[i+1].toInt() shl 8)
            if (value > 0 && prev <= 0) count++
            prev = value
        }
        return count * 100
    }

    @Test fun delayedJoinPreservesOrderAndPitchAndReturnsToZeroDelay() {
        for (rate in listOf(8000, 16000, 44100, 48000)) {
            val audio = OpeningAudio(rate / 100)
            val heard = mutableListOf<Int>()
            repeat(450) { i ->
                val note = when (i) {
                    in 273..302 -> 800
                    in 310..342 -> 1200
                    in 388..403 -> 500
                    else -> 0
                }
                val bytes = samples(rate, i, note)
                val before = bytes.clone()
                assertTrue(audio.capture(bytes, i >= 300))
                if (i < 300) assertTrue(bytes.all { it == 0.toByte() })
                if (i >= 383) assertArrayEquals(before, bytes)
                val f = frequency(bytes)
                if (f > 0) heard.add(f)
            }
            assertEquals(0, audio.pending)
            assertTrue(heard.count { it in 700..900 } in 20..31)
            assertTrue(heard.count { it in 1100..1300 } in 20..34)
            // A partial frame at a transition has fewer zero crossings. Check the
            // sustained notes and their order, ignoring only those 10 ms boundaries.
            val notes = heard.windowed(4).mapNotNull { window ->
                when {
                    window.all { it in 700..900 } -> 800
                    window.all { it in 1100..1300 } -> 1200
                    window.all { it in 400..600 } -> 500
                    else -> null
                }
            }
            assertEquals(listOf(800, 1200, 500), notes.filterIndexed { i, n -> i == 0 || notes[i-1] != n })
        }
    }

    @Test fun continuousSpeechOrRoadNoiseAlsoCatchesUp() {
        val audio = OpeningAudio(480)
        repeat(3400) { i ->
            val packet = samples(48000, i, 333)
            assertTrue(audio.capture(packet, i >= 370))
            if (i >= 370) assertTrue(frequency(packet) in 200..500)
        }
        assertEquals(0, audio.pending)
    }

    @Test fun noDelayWhenWaitingSilentlyOrAfterDiscard() {
        val audio = OpeningAudio(160)
        repeat(900) { i -> audio.capture(samples(16000, i), false) }
        assertTrue(audio.pending <= 160 * 16)
        val first = samples(16000, 0, 800)
        val expected = first.clone()
        audio.capture(first, true)
        assertArrayEquals(expected, first)
        assertEquals(0, audio.pending)
        repeat(225) { i -> audio.capture(samples(16000, i, 700), false) }
        audio.clear()
        audio.capture(first, true)
        assertArrayEquals(expected, first)
    }

    @Test fun nativeGateHandlesMutedPositionAndWipesEarlySpeechOnPause() {
        val length = 960
        val raw = ByteBuffer.allocateDirect(length)
        var starts = 0
        var failures = 0
        var metered = 0
        val gate = CaptureGate({ starts++ }, { if (frequency(it) > 0) metered++ }, { failures++ })
        fun packet(hz: Int, mono: Boolean = true): Int {
            raw.clear()
            raw.put(samples(48000, 0, hz)) // position == capacity on muted WebRTC callbacks
            gate.process(raw, length, mono)
            val out = ByteArray(length)
            raw.get(out)
            return frequency(out)
        }
        assertEquals(0, packet(200))
        gate.prime()
        repeat(90) { assertEquals(0, packet(900)) }
        assertEquals(90, metered)
        assertEquals(1, starts)
        gate.discard()
        assertEquals(0, packet(300))
        gate.live()
        assertEquals(500, packet(500))
        assertEquals(2, starts)
        assertEquals(0, failures)
        assertEquals(0, packet(500, false))
        assertEquals(1, failures)
        assertEquals(0, packet(500))
    }

    @Test fun noSamplesEscapeBeforeTheActualLiveSignal() {
        val gate = CaptureGate({}, {}, { fail() })
        fun block(i: Int, hz: Int): Int {
            val bytes = samples(16000, i, hz)
            gate.process(ByteBuffer.wrap(bytes), bytes.size, true)
            return frequency(bytes)
        }
        gate.prime()
        repeat(120) { i -> assertEquals(0, block(i, if (i in 5..35) 700 else 0)) }
        gate.live()
        val out = List(120) { block(it, 0) }
        assertTrue("$out", out.count { it in 600..800 } in 20..31)
        assertTrue(out.takeLast(50).all { it == 0 })
    }
}
