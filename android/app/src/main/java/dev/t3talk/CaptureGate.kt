package dev.t3talk

import java.nio.ByteBuffer

/**
 * Single owner for the audio callback and the UI's synchronous discard boundary. Closed
 * always wins against a pending start. No AudioManager / WebRTC / blocking calls under lock.
 */
internal class CaptureGate(
    private val first: () -> Unit,
    private val meter: (ByteArray) -> Unit,
    private val failure: () -> Unit,
) {
    private enum class State { OFF, LOCAL, LIVE }
    private var state = State.OFF
    private var lead: OpeningAudio? = null
    private var frame = ByteArray(0)
    private var reported = false
    private var uploading = false
    private var probeFrame = 0

    @Synchronized fun prime() {
        if (state == State.OFF) state = State.LOCAL
    }

    @Synchronized fun live() {
        state = State.LIVE
    }

    @Synchronized fun discard() {
        state = State.OFF
        frame.fill(0)
        lead?.clear()
        lead = null
        reported = false
    }

    @Synchronized fun process(buffer: ByteBuffer, bytes: Int, mono16: Boolean) {
        buffer.clear()
        if (frame.size != buffer.capacity()) {
            if (lead != null) reject()
            frame.fill(0)
            frame = ByteArray(buffer.capacity())
        }
        if (state != State.OFF && bytes == frame.size && mono16 && bytes >= 2 && bytes % 2 == 0) {
            buffer.get(frame)
            if (!reported) {
                reported = true
                VoiceTiming.mark("capture")
                first()
            }
            if (BuildConfig.TEST_TONE && VoiceTiming.probe) VoiceTiming.inject(probeFrame++, frame)
            meter(frame)
            val live = state == State.LIVE
            if (live && !uploading) {
                uploading = true
                VoiceTiming.mark("upload")
            }
            if (!live && lead == null) lead = OpeningAudio(bytes / 2)
            val audio = lead
            if (audio != null) {
                if (!audio.capture(frame, live)) reject()
                if (live && audio.pending == 0) {
                    lead = null
                    VoiceTiming.mark("caughtUp")
                }
            }
        } else {
            if (state != State.OFF && !mono16) reject()
            frame.fill(0)
        }
        buffer.rewind()
        buffer.put(frame)
        buffer.rewind()
        frame.fill(0)
    }

    private fun reject() {
        discard()
        failure()
    }
}
