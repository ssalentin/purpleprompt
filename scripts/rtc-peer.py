"""Linux stand-in for the Android audio driver and native WebRTC JNI.

Only RTP, SDP and data-channel frames cross this boundary. Android's Kotlin
Gateway and LiveCall perform the HTTP requests, dispatch and job polling.
Run via LiveIntegrationTest. No T3 device credential is passed into this process.
"""
import asyncio
import base64
import json
import sys

import numpy as np
from aiortc import RTCPeerConnection, RTCConfiguration, RTCSessionDescription
from aiortc.mediastreams import MediaStreamError

from synthetic_mic import SyntheticMic


def emit(kind, payload=""):
    print(json.dumps({"type": kind, "data": payload}), flush=True)


async def bridge(wav, early=False):
    pc = RTCPeerConnection(RTCConfiguration(iceServers=[]))
    dc = pc.createDataChannel("oai-events")
    mic = SyntheticMic(wav)
    pc.addTrack(mic)
    closed = asyncio.Event()
    speech_frames = 0

    @pc.on("track")
    def on_track(track):
        async def receive():
            nonlocal speech_frames
            try:
                while True:
                    frame = await track.recv()
                    if np.abs(frame.to_ndarray().astype(float)).max() > 350:
                        speech_frames += 1
                        if speech_frames % 2 == 0:
                            emit("audio", speech_frames)
            except MediaStreamError:
                return
        asyncio.create_task(receive())

    @pc.on("connectionstatechange")
    def on_state():
        emit("network", pc.connectionState)

    @dc.on("message")
    def on_message(frame):
        emit("event", frame)
        if json.loads(frame).get("type") == "session.closed":
            closed.set()

    reader = asyncio.StreamReader(limit=16 * 1024 * 1024)
    loop = asyncio.get_running_loop()
    await loop.connect_read_pipe(lambda: asyncio.StreamReaderProtocol(reader), sys.stdin)
    try:
        if early:
            # Feed the WAV through the app's capture gate before sending the fixture over RTP.
            if len(mic.voice) > 60 * 48000:
                raise ValueError("Use a short speech fixture")
            emit("fixture", base64.b64encode(mic.voice.astype("<i2").tobytes()).decode())
            block = json.loads(await reader.readline())
            assert block["type"] == "fixture"
            mic.voice = np.frombuffer(base64.b64decode(block["data"]), dtype="<i2")
        # Match Android: publish the original offer as soon as the local SDP is set.
        offer = await pc.createOffer()
        await pc.setLocalDescription(offer)
        emit("offer", offer.sdp)
        while line := await reader.readline():
            message = json.loads(line)
            kind, data = message["type"], message["data"]
            if kind == "answer":
                await pc.setRemoteDescription(RTCSessionDescription(data, "answer"))
            elif kind == "mic":
                if data and mic.start_at is None:
                    mic.start_at = mic.pts + (0 if early else 48000)
                mic.muted = not data
            elif kind == "send":
                dc.send(data)
            elif kind == "close":
                if data and dc.readyState == "open":
                    dc.send(data)
                    try:
                        await asyncio.wait_for(closed.wait(), 2.5)
                    except TimeoutError:
                        pass
                break
    finally:
        await pc.close()


if __name__ == "__main__":
    asyncio.run(bridge(sys.argv[1], sys.argv[2:3] == ["early"]))
