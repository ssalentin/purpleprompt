"""Paced PCM input for the optional WebRTC integration checks. No sound device required."""
import asyncio
import time
import wave
from fractions import Fraction

import numpy as np
from aiortc import AudioStreamTrack
from av import AudioFrame


class SyntheticMic(AudioStreamTrack):
    def __init__(self, path):
        super().__init__()
        with wave.open(str(path)) as clip:
            assert clip.getnchannels() == 1 and clip.getsampwidth() == 2
            raw = np.frombuffer(clip.readframes(clip.getnframes()), dtype="<i2")
            self.voice = np.interp(np.arange(0, len(raw), clip.getframerate() / 48000),
                                   np.arange(len(raw)), raw).astype(np.int16)
        self.start_at = None
        self.muted = False
        self.pts = 0
        self.began = None

    async def recv(self):
        if self.began is None:
            self.began = time.monotonic()
        await asyncio.sleep(max(0, self.began + self.pts / 48000 - time.monotonic()))
        frame = np.zeros(960, dtype=np.int16)
        if self.start_at is not None and not self.muted:
            idx = self.pts - self.start_at
            if idx >= 0:
                segment = self.voice[idx:idx + 960]
                frame[:len(segment)] = segment
        audio = AudioFrame.from_ndarray(frame.reshape(1, -1), format="s16", layout="mono")
        audio.sample_rate = 48000
        audio.pts = self.pts
        audio.time_base = Fraction(1, 48000)
        self.pts += 960
        return audio
