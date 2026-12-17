"""Opt-in real voice test. Uses synthetic speech, never opens a microphone.

Requires Python 3.13, aiortc, numpy and a short mono 16-bit WAV. The exchange
helper reads an SDP offer from standard input and returns {sdp, mode} JSON.
For an end-to-end run set TALK_URL and TALK_TOKEN_FILE; see docs/testing.md.
"""
import argparse
import asyncio
import json
import os
import time
import urllib.request
import uuid
from pathlib import Path

import numpy as np
from aiortc import RTCConfiguration, RTCPeerConnection, RTCSessionDescription


from synthetic_mic import SyntheticMic


def api(path, payload=None):
    token = Path(os.environ["TALK_TOKEN_FILE"]).read_text().strip()
    req = urllib.request.Request(os.environ["TALK_URL"].rstrip("/") + path,
                                 data=json.dumps(payload).encode() if payload is not None else None,
                                 headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=40) as res:
        return json.load(res)


async def run(args):
    pc = RTCPeerConnection(RTCConfiguration(iceServers=[]))
    dc = pc.createDataChannel("oai-events")
    mic = SyntheticMic(args.wav)
    pc.addTrack(mic)
    events = asyncio.Queue()
    heard = 0
    start = time.monotonic()

    def log(*parts):
        print("%.2fs" % (time.monotonic() - start), *parts, flush=True)

    @pc.on("track")
    def track_opened(track):
        async def receive():
            nonlocal heard
            try:
                while True:
                    frame = await track.recv()
                    if np.abs(frame.to_ndarray().astype(float)).max() > 350:
                        heard += 1
            except Exception:
                return
        asyncio.create_task(receive())

    @dc.on("message")
    def message(data):
        events.put_nowait(json.loads(data))

    @pc.on("connectionstatechange")
    def connected():
        log("rtc", pc.connectionState)

    try:
        await pc.setLocalDescription(await pc.createOffer())
        if args.exchange:
            child = await asyncio.create_subprocess_exec("node", args.exchange, stdin=-1, stdout=-1)
            raw, _ = await child.communicate(pc.localDescription.sdp.encode())
            if child.returncode:
                raise RuntimeError("Signalling failed")
            reply = json.loads(raw)
        else:
            reply = await asyncio.to_thread(api, "/v1/session", {"sdp": pc.localDescription.sdp, "voice": args.voice})
        await pc.setRemoteDescription(RTCSessionDescription(reply["sdp"], "answer"))
        sub = reply["mode"] == "chatgpt"
        delegation = None
        received = ""
        output = ""
        answered = False
        done_at = None
        close_sent = False
        sent_audio = 0
        close_ok = False
        while time.monotonic() - start < args.timeout:
            if delegation and not answered and time.monotonic() - delegation[1] > .75:
                if not received.strip():
                    raise RuntimeError("No user transcript for delegation")
                if args.exchange:
                    result = "Die geprüfte Antwort lautet sechsundfünfzig."
                else:
                    result = await dispatch(received.strip(), args)
                log("delivery", "verified" if not args.exchange else "fixture")
                if sub:
                    data = {"type": "delegation.context.append", "delegation_item_id": delegation[0],
                            "channel": "speakable", "content": [{"type": "input_text", "text": result}]}
                else:
                    data = {"type": "session.commentary.append", "delegation_id": delegation[0], "content": result}
                data["event_id"] = str(uuid.uuid4())
                dc.send(json.dumps(data))
                answered = True
                sent_audio = heard
                output = ""
            if done_at and time.monotonic() > done_at and not close_sent:
                dc.send(json.dumps({"type": "session.close"}))
                close_sent = True
            try:
                event = await asyncio.wait_for(events.get(), timeout=.2)
            except TimeoutError:
                if pc.connectionState in ("failed", "closed"):
                    break
                continue
            typ = event["type"]
            if typ in ("input_transcript.added", "output_transcript.added",
                       "session.input_transcript.delta", "session.output_transcript.delta"):
                delta = event["item"]["text"] if sub else event["delta"]
                if "input" in typ:
                    received += delta
                else:
                    output += delta
                if answered and (args.expect.casefold() in output.casefold() or
                                 (args.expect == "56" and "sechsundfünfzig" in output.casefold())) and not done_at:
                    log("expected answer in transcript")
                    done_at = time.monotonic() + 2.5
            elif typ == "session.started":
                log(typ, reply["mode"])
                mic.start_at = mic.pts + 48000
            elif typ in ("delegation.created", "session.delegation.created"):
                item = event["item"] if sub else event["delegation"]
                log("delegation", item["target"], "input characters", len(received))
                assert item["target"] == "client" and not delegation
                delegation = (item["id"], time.monotonic())
            elif typ == "error":
                raise RuntimeError("Live error " + str(event.get("error", {}).get("code")))
            elif typ == "session.closed":
                close_ok = True
                break
        log("audible frames after result", heard - sent_audio, "session.closed", close_ok)
        if not (answered and done_at and heard - sent_audio > 8 and close_sent):
            raise RuntimeError("Spoken reply missing. Transcript lengths " + str((len(received), len(output))))
    finally:
        if dc.readyState == "open" and not locals().get("close_sent"):
            dc.send(json.dumps({"type": "session.close"}))
            await asyncio.sleep(.2)
        await pc.close()


async def dispatch(text, args):
    catalog = await asyncio.to_thread(api, "/v1/bootstrap")
    project_id = next((p["id"] for p in catalog["projects"] if p["title"] == args.project), args.project)
    cmd = {"sessionId": str(uuid.uuid4()), "requestId": str(uuid.uuid4()),
           "projectId": project_id, "message": text}
    if args.model:
        chosen = next(model for model in catalog["models"] if model["model"] == args.model)
        cmd.update(provider=chosen["provider"], model=args.model)
    job = await asyncio.to_thread(api, "/v1/dispatch", cmd)
    assert job["watching"] and job["threadId"]
    replay = await asyncio.to_thread(api, "/v1/dispatch", cmd)
    assert job == replay, "Duplicate delivery opened a second job"
    from urllib.parse import urlencode
    query = {"id": job["threadId"]}
    if job.get("runId"):
        query["run"] = job["runId"]
    if args.receipt:
        Path(args.receipt).write_text(json.dumps(query))
    for _ in range(60):
        await asyncio.sleep(1.2)
        detail = await asyncio.to_thread(api, "/v1/thread?" + urlencode(query))
        if detail["status"] in ("completed", "idle"):
            assert args.expect.casefold() in detail["text"].casefold() or (args.expect == "56" and "sechsundfünfzig" in detail["text"].lower())
            print("T3 verified", detail["status"], detail["model"], flush=True)
            return detail["text"][:300]
        if detail["status"] in ("failed", "cancelled", "interrupted"):
            raise RuntimeError("T3 " + detail["status"])
    raise RuntimeError("Timed out waiting for T3")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("wav", type=Path)
    parser.add_argument("--exchange")
    parser.add_argument("--voice", default="default")
    parser.add_argument("--expect", default="56")
    parser.add_argument("--timeout", type=int, default=120)
    parser.add_argument("--project", default="auto")
    parser.add_argument("--model")
    parser.add_argument("--receipt")
    asyncio.run(run(parser.parse_args()))
