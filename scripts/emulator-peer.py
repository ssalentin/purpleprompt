#!/usr/bin/env python3
"""Standalone offline Purple Prompt + GPT-Live peer for Android emulator CI.

Binds HTTP and WebRTC UDP sockets strictly to 127.0.0.1 (default port 19131 for
`adb reverse tcp:19131 tcp:19131`) and advertises `--host-candidate` (default
10.0.2.2, emulator host loopback alias) in SDP answers.
"""
from __future__ import annotations

import argparse, array, asyncio, hmac, ipaddress, json, math, re, secrets, time, uuid
from datetime import UTC, datetime
from fractions import Fraction
from typing import Any

from aiohttp import web
import aioice.ice
from aiortc import AudioStreamTrack, RTCConfiguration, RTCPeerConnection, RTCSessionDescription
from aiortc.mediastreams import MediaStreamError
from av import AudioFrame

PAIR_CODE = "emu_only_1234567890"
PROJECT_ID, PROJECT_TITLE = "proj-emu", "Android Builds"
MODEL_ID, MODEL_LABEL = "mock-model", "Mock Model"
USER_ORDER, ANSWER_TEXT = "Prüfe meinen Android Build", "Emulatorantwort"
LIVE_STATUSES = frozenset({"preparing", "queued", "starting", "running", "waiting"})


def now_iso() -> str:
    return datetime.now(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")


def jresp(body: Any, status: int = 200) -> web.Response:
    return web.json_response(body, status=status, headers={"Cache-Control": "no-store"})


async def jbody(req: web.Request) -> dict[str, Any] | None:
    try:
        data = await req.json()
        return data if isinstance(data, dict) else None
    except Exception:
        return None


def rewrite_sdp(sdp: str, host: str) -> str:
    if host == "127.0.0.1":
        return sdp
    return "".join(
        l.replace("127.0.0.1", host, 1) if l.startswith("c=IN IP4 127.0.0.1")
        else re.sub(r"(\s)127\.0\.0\.1(\s)", rf"\g<1>{host}\g<2>", l, count=1) if l.startswith("a=candidate:")
        else l
        for l in sdp.splitlines(keepends=True)
    )


class ToneTrack(AudioStreamTrack):
    """Paced soft 440 Hz sine wave (48 kHz mono s16, 20 ms frames, stdlib only)."""

    def __init__(self) -> None:
        super().__init__()
        self._pts, self._start = 0, None
        self.silent = False

    async def recv(self) -> AudioFrame:
        if self.readyState != "live":
            raise MediaStreamError
        self._start = self._start or time.monotonic()
        if (delay := self._start + self._pts / 48000.0 - time.monotonic()) > 0:
            await asyncio.sleep(delay)
        step, base = 2.0 * math.pi * 440.0 / 48000.0, self._pts
        pcm = array.array("h", (int(2400.0 * math.sin(step * (base + i))) for i in range(960)))
        frame = AudioFrame(format="s16", layout="mono", samples=960)
        frame.sample_rate, frame.pts, frame.time_base = 48000, base, Fraction(1, 48000)
        frame.planes[0].update(bytes(1920) if self.silent else pcm.tobytes())
        self._pts += 960
        return frame


class EmulatorPeer:
    def __init__(self, host_candidate: str) -> None:
        self.host_candidate = host_candidate
        self.tokens: set[str] = set()
        self.next_farewell = False
        self.next_delay = False
        self.mode = "chatgpt"
        self.setup_ms = 0
        self.reject_ticket = False
        self.counters_order = []
        self.channel = None
        self.main: str | None = None
        self.counters = {k: 0 for k in ("paired", "started", "receivedAudio", "dispatches", "answered", "muted", "resumed", "closed")}
        self.counters.update(videoFrames=0, videoOffers=0, snapshots=0, mainLaunches=0, mainResumes=0, goodbyeTailMs=0, openingLow=0, openingHigh=0)
        self.counters.update(tickets=0, sessions=0, rejected=0, earlyCommands=0, instantStarts=0)
        self.threads: dict[str, dict[str, Any]] = {}
        self.receipts: dict[str, dict[str, Any]] = {}
        self.pcs: set[RTCPeerConnection] = set()
        self.tasks: set[asyncio.Task[Any]] = set()
        self._seq = 0

    def _id(self, prefix: str) -> str:
        self._seq += 1
        return f"{prefix}_{self._seq}"

    def _spawn(self, coro: Any) -> None:
        t = asyncio.create_task(coro)
        self.tasks.add(t)
        t.add_done_callback(self.tasks.discard)

    def _thread_json(self, t: dict[str, Any]) -> dict[str, Any]:
        return {k: t[k] for k in ("id", "title", "status", "projectId", "project", "model", "runId", "updatedAt", "text", "answer")} | {
            "waiting": False, "activity": list(t["activity"]), "link": None, "children": 0, "parent": None,
        }

    async def pair(self, req: web.Request) -> web.Response:
        data = await jbody(req)
        if not data or not isinstance(data.get("code"), str):
            return jresp({"error": "invalid", "message": "Ungültige Kopplungsanfrage."}, 400)
        if not hmac.compare_digest(data["code"], PAIR_CODE):
            return jresp({"error": "invalid_code", "message": "Der Kopplungscode ist ungültig oder abgelaufen."}, 401)
        token = secrets.token_urlsafe(32)
        self.tokens.add(token)
        self.counters["paired"] += 1
        return jresp({"token": token, "device": {"id": str(uuid.uuid4()), "name": str(data.get("name") or "emulator")[:60], "created": int(time.time() * 1000)}}, 201)

    async def bootstrap(self, _: web.Request) -> web.Response:
        return jresp({
            "projects": [{"id": "proj-server", "title": "Serverprojekt"},
                         {"id": PROJECT_ID, "title": PROJECT_TITLE}],
            "defaultProjectId": "proj-server",
            "models": [{"provider": "codex", "model": MODEL_ID, "label": MODEL_LABEL,
                        "options": [{"id": "effort", "values": ["medium", "high"], "default": "medium"}]}],
            "liveModels": ["gpt-live-1.2"], "liveVideo": "h264", "frameCheck": self.mode == "chatgpt",
            "mode": self.mode, "voices": ["marin" if self.mode == "api" else "default"],
            "instantConnect": self.mode == "api", "access": "full-access", "version": 1,
            "mainThreads": [{"projectId": PROJECT_ID, "threadId": self.main}] if self.main else [],
        })

    async def threads_list(self, req: web.Request) -> web.Response:
        q, proj = (req.query.get("q") or "").strip().casefold(), (req.query.get("project") or "").strip()
        try:
            cursor = int(req.query.get("cursor") or "0")
            assert cursor >= 0
        except (ValueError, AssertionError):
            return jresp({"error": "invalid", "message": "Ungültiger Cursor."}, 400)
        items = [t for t in reversed(self.threads.values())
                 if (not proj or proj == "auto" or t["projectId"] == proj)
                 and (not q or q in t["title"].casefold() or q in t["text"].casefold())]
        # A separate open conversation is available only in the destination picker.
        # Selecting the existing main thread clears an override by design.
        if req.query.get("settled") == "0" and not q and self.main in self.threads and proj in ("", PROJECT_ID):
            items.append(self.threads[self.main] | {"id": "other-thread", "title": "Design besprechen",
                                                    "runId": "other-run", "status": "completed"})
        active = sum(1 for t in items if t["status"] in LIVE_STATUSES)
        return jresp({"threads": [] if cursor > 0 else [self._thread_json(t) for t in items], "nextCursor": None, "activeCount": active})

    async def dispatch(self, req: web.Request) -> web.Response:
        data = await jbody(req)
        if not data or not isinstance(data.get("message"), str) or not data["message"].strip():
            return jresp({"error": "invalid", "message": "Nachricht fehlt."}, 400)
        if isinstance(rid := data.get("requestId"), str) and rid in self.receipts:
            return jresp(self.receipts[rid])
        proj = str(data.get("projectId") or "proj-server")
        if proj == "auto":
            proj = str(data.get("fallbackProjectId") or "proj-server")
        tid = data["threadId"] if isinstance(data.get("threadId"), str) and data["threadId"] in self.threads else self._id("thread-emu")
        main = data.get("threadMode") == "project" and proj == PROJECT_ID and data.get("direct") is True
        if main:
            if self.main is None:
                self.main = tid
                self.counters["mainLaunches"] += 1
            else:
                tid = self.main
                self.counters["mainResumes"] += 1
        run_id, ts = self._id("run-emu"), now_iso()
        self.threads[tid] = {
            "id": tid, "title": "Android-Build prüfen", "status": "running", "projectId": proj,
            "project": PROJECT_TITLE, "model": str(data.get("model") or MODEL_LABEL), "runId": run_id,
            "updatedAt": ts, "text": "Build wird geprüft …", "answer": "", "polls": 0,
            "finishedAt": time.monotonic() + 1.0,
            "activity": [{"text": "Build wird geprüft …", "time": ts, "kind": "command_execution"}],
        }
        self.counters["dispatches"] += 1
        out = {"threadId": tid, "runId": run_id, "projectId": proj, "text": "Gestartet in Purple Prompt.", "watching": True}
        out["main"] = main
        if isinstance(rid, str) and rid:
            self.receipts[rid] = out
        return jresp(out)

    async def thread_detail(self, req: web.Request) -> web.Response:
        if not (t := self.threads.get(req.query.get("id") or "")):
            return jresp({"error": "t3_not_found", "message": "Thread nicht gefunden."}, 404)
        if t["status"] == "running":
            t["polls"] += 1
            if wait := int(req.query.get("waitMs") or "0"):
                await asyncio.sleep(max(0, min(t["finishedAt"] - time.monotonic(), wait / 1000)))
            if time.monotonic() >= t["finishedAt"]:
                ts = now_iso()
                t.update(status="completed", text=ANSWER_TEXT, answer=ANSWER_TEXT, updatedAt=ts)
                t["activity"].append({"text": ANSWER_TEXT, "time": ts, "kind": "assistant_message"})
        result = self._thread_json(t)
        if req.query.get("full") == "1":
            result.update(history=True, answer=(
                "## Buildbericht\n\n**Alle Tests** sind grün.\n\n"
                "| Prüfung | Ergebnis |\n| :--- | ---: |\n| WebRTC | Bestanden |\n\n"
                "- [x] Signatur prüfen\n- [ ] Freigabe vorbereiten"
            ))
        return jresp(result)

    async def messages(self, req: web.Request) -> web.Response:
        if req.query.get("id") not in self.threads:
            return jresp({"error": "t3_not_found"}, 404)
        return jresp({"messages": [
            {"id": "m1", "user": True, "text": USER_ORDER, "time": now_iso()},
            {"id": "m2", "user": False, "text": "**Testprotokoll**\n\n```shell\n./gradlew test\n```", "time": now_iso()}
        ], "earlier": None})

    async def interrupt(self, req: web.Request) -> web.Response:
        data = await jbody(req)
        if data and isinstance(tid := data.get("threadId"), str) and tid in self.threads:
            self.threads[tid].update(status="interrupted", updatedAt=now_iso())
        return jresp({"status": "interrupt_requested"})

    def _attach_channel(self, pc: RTCPeerConnection, ch: Any, tone: ToneTrack, farewell: bool,
                        api: bool, instant: bool) -> None:
        if ch.label != "oai-events":
            return
        started = closing = False
        tone_ended: float | None = None
        send = lambda ev: ch.send(json.dumps(ev, ensure_ascii=False)) if ch.readyState == "open" else None

        async def drive() -> None:
            nonlocal started, tone_ended
            if started or closing or ch.readyState != "open":
                return
            started = True
            self.channel = ch
            send({"type": "session.started", "event_id": self._id("evt"), "session": {"id": self._id("live")}})
            self.counters["started"] += 1
            if instant:
                self.counters["instantStarts"] += 1
            await asyncio.sleep(0.2)
            if closing or ch.readyState != "open":
                return
            turn_id = self._id("turn")
            if api:
                send({"type": "session.input_transcript.delta", "event_id": self._id("evt"), "delta": USER_ORDER})
                send({"type": "session.delegation.created", "event_id": self._id("evt"),
                      "delegation": {"type": "delegation", "id": self._id("del"), "target": "client"}})
                return
            if farewell:
                send({"type": "input_transcript.added", "item": {"text": "Danke, tschüss!"}})
                await asyncio.sleep(.2)
                send({"type": "turn.done", "turn": {"role": "user", "id": turn_id,
                                                       "transcript": "Danke, tschüss!", "end_ms": 400}})
                # The transcript is available well before the final audible syllable.
                await asyncio.sleep(.2)
                send({"type": "output_transcript.added", "item": {"text": "Tschüss, bis bald!"}})
                await asyncio.sleep(.3)
                tone.silent = False
                await asyncio.sleep(1.7)
                tone.silent = True
                tone_ended = time.monotonic()
                return
            send({"type": "input_transcript.added", "event_id": self._id("evt"),
                  "item": {"id": self._id("in"), "type": "input_transcript", "text": USER_ORDER}})
            send({"type": "delegation.created", "event_id": self._id("evt"),
                  "item": {"type": "delegation", "id": self._id("del"), "target": "client", "user_bidi_turn_id": turn_id}})
            await asyncio.sleep(0.3)
            if not closing:
                send({"type": "turn.done", "event_id": self._id("evt"),
                      "turn": {"id": turn_id, "role": "user", "end_ms": 1200, "transcript": USER_ORDER}})

        @ch.on("message")
        def on_msg(raw: Any) -> None:
            nonlocal closing
            try:
                msg = json.loads(raw) if isinstance(raw, str) else None
            except json.JSONDecodeError:
                return
            if not isinstance(msg, dict):
                return
            typ = msg.get("type")
            if typ == "session.start" or not started:
                self.counters["earlyCommands"] += 1
            if api and typ == "session.commentary.append" and msg.get("delegation_id"):
                if ANSWER_TEXT in msg.get("content", ""):
                    self.counters["answered"] += 1
                    send({"type": "session.output_transcript.delta", "event_id": self._id("evt"), "delta": ANSWER_TEXT})
            elif typ == "delegation.context.append" and msg.get("channel") == "speakable" and msg.get("delegation_item_id"):
                text = " ".join(p.get("text", "") for p in (msg.get("content") or []) if isinstance(p, dict))
                if ANSWER_TEXT in text:
                    self.counters["answered"] += 1
                    send({"type": "output_transcript.added", "event_id": self._id("evt"),
                          "item": {"id": self._id("out"), "type": "output_transcript", "text": ANSWER_TEXT}})
            elif typ in ("input_audio.pause", "input_audio.resume"):
                self.counters["muted" if typ.endswith("pause") else "resumed"] += 1
            elif typ == "session.close":
                closing = True
                if farewell and tone_ended is not None:
                    self.counters["goodbyeTailMs"] = round(1000 * (time.monotonic() - tone_ended))
                self.counters["closed"] += 1
                send({"type": "session.closed", "event_id": self._id("evt"), "reason": "close_requested"})
                self._spawn(self._close_pc_later(pc))

        self._spawn(drive()) if ch.readyState == "open" else ch.on("open", lambda: self._spawn(drive()))

    async def _close_pc_later(self, pc: RTCPeerConnection) -> None:
        await asyncio.sleep(0.3)
        self.pcs.discard(pc)
        await pc.close()

    async def session(self, req: web.Request) -> web.Response:
        data = await jbody(req)
        instant = req.path == "/v1/connection"
        mode, setup_ms = self.mode, self.setup_ms
        sdp = data.get("sdp") if data else None
        if not isinstance(sdp, str) or not sdp.startswith("v=0"):
            return jresp({"error": "invalid", "message": "Ungültiges WebRTC-Audioangebot."}, 400)
        if data.get("mode", mode) != mode or (instant and mode != "api"):
            return jresp({"error": "voice_mode"}, 409)
        if instant:
            if self.reject_ticket:
                self.counters["rejected"] += 1
                return jresp({"error": "unavailable"}, 503)
            if "a=candidate:" not in sdp or "a=sendrecv" not in sdp or data.get("voice") != "marin":
                return jresp({"error": "incomplete_offer"}, 400)
        else:
            self.counters["sessions"] += 1
        if "m=video " in sdp:
            # Exercise the actual gateway validator without logging the SDP.
            checker = await asyncio.create_subprocess_exec("node", "--input-type=module", "-e",
                "import {videoOffer} from './server/dist/src/video.js';"
                "import {readFileSync} from 'node:fs';videoOffer(readFileSync(0,'utf8'),'gpt-live-1.2')",
                stdin=asyncio.subprocess.PIPE)
            await checker.communicate(sdp.encode())
            if checker.returncode:
                return jresp({"error": "invalid"}, 400)
            self.counters["videoOffers"] += 1
        probe, self.next_delay = self.next_delay, False
        if probe:
            # Both test tones finish on the phone long before the SDP answer exists.
            await asyncio.sleep(1.25)
        if setup_ms:
            await asyncio.sleep(setup_ms / 1000)
        pc = RTCPeerConnection(RTCConfiguration(iceServers=[]))
        self.pcs.add(pc)

        @pc.on("connectionstatechange")
        async def on_state() -> None:
            if pc.connectionState in ("failed", "closed"):
                self.pcs.discard(pc)
                await pc.close()

        @pc.on("track")
        def on_track(track: Any) -> None:
            async def consume() -> None:
                try:
                    while True:
                        frame = await track.recv()
                        if track.kind == "video":
                            self.counters["videoFrames"] += 1
                            continue
                        if probe:
                            import numpy as np
                            signal = frame.to_ndarray().reshape(-1)[::len(frame.layout.channels)]
                            spectrum = np.abs(np.fft.rfft(signal * np.hanning(signal.size)))
                            peak = int(np.argmax(spectrum))
                            frequency = peak * frame.sample_rate / signal.size
                            if spectrum[peak] > 12000:
                                for target, key in [(760, "openingLow"), (1180, "openingHigh")]:
                                    if abs(frequency - target) < 70:
                                        self.counters[key] += 1
                                        if not self.counters_order or self.counters_order[-1] != target:
                                            self.counters_order.append(target)
                        self.counters["receivedAudio"] += 1
                except (MediaStreamError, asyncio.CancelledError):
                    return
            self._spawn(consume())

        farewell, self.next_farewell = self.next_farewell, False
        tone = ToneTrack()
        tone.silent = farewell
        pc.on("datachannel", lambda ch: self._attach_channel(pc, ch, tone, farewell, mode == "api", instant))
        # AVD candidates are behind NAT. Accept connectivity checks from the phone only,
        # as a passive server would. Both APKs use this identical local WebRTC peer.
        offer = "".join(line for line in sdp.splitlines(keepends=True)
                        if not line.startswith(("a=candidate:", "a=end-of-candidates")))
        try:
            await pc.setRemoteDescription(RTCSessionDescription(offer, "offer"))
            pc.addTrack(tone)
            await pc.setLocalDescription(await pc.createAnswer())
        except Exception:
            self.pcs.discard(pc)
            await pc.close()
            return jresp({"error": "invalid", "message": "Ungültiges WebRTC-Audioangebot."}, 400)
        answer = rewrite_sdp(pc.localDescription.sdp, self.host_candidate)
        if instant:
            self.counters["tickets"] += 1
            return jresp({"validForMs": 60000, "sdp": answer}, 201)
        return jresp({"mode": mode, "sdp": answer}, 201)

    async def shutdown(self, _: web.Application) -> None:
        for t in list(self.tasks):
            t.cancel()
        await asyncio.gather(*list(self.tasks), return_exceptions=True)
        pcs, self.pcs = list(self.pcs), set()
        await asyncio.gather(*(pc.close() for pc in pcs), return_exceptions=True)

    def app(self) -> web.Application:
        aioice.ice.get_host_addresses = lambda use_ipv4, use_ipv6: ["127.0.0.1"] if use_ipv4 else []

        @web.middleware
        async def require_token(req: web.Request, handler: Any) -> web.StreamResponse:
            if req.path.startswith("/v1/") and req.path != "/v1/pair":
                hdr = req.headers.get("Authorization", "")
                tok = next((t for t in self.tokens if hdr.startswith("Bearer ") and hmac.compare_digest(hdr[7:], t)), None)
                if not tok:
                    return jresp({"error": "unpaired", "message": "Bitte dieses Telefon mit dem Server verbinden."}, 401)
                req["token"] = tok
                # Constant per-request delay independent of when the app chooses to poll.
                await asyncio.sleep(.08)
            return await handler(req)

        async def healthz(_: web.Request) -> web.Response: return jresp({"ok": True})
        async def state(_: web.Request) -> web.Response:
            received, lost = 0, 0
            for pc in tuple(self.pcs):
                for stream in (await pc.getStats()).values():
                    if stream.type == "inbound-rtp" and stream.kind == "video":
                        received += stream.packetsReceived
                        lost += stream.packetsLost
            return jresp(dict(self.counters, opening=self.counters_order, videoPackets=received, videoLost=lost))
        async def delayed(_: web.Request) -> web.Response:
            self.next_delay = True
            return jresp({"ok": True})
        async def benchmark(req: web.Request) -> web.Response:
            self.mode = req.match_info["mode"]
            delay = req.match_info["delay"]
            self.reject_ticket = delay == "reject"
            self.setup_ms = 0 if self.reject_ticket else int(delay)
            for pc in tuple(self.pcs):
                if pc.connectionState != "connected":
                    await pc.close()
            return jresp({"ok": True})
        async def farewell(_: web.Request) -> web.Response:
            self.next_farewell = True
            return jresp({"ok": True})

        async def camera_command(req: web.Request) -> web.Response:
            command = {"off": "Kamera aus.", "flip": "Kamera wechseln.", "on": "Frontkamera an.",
                       "check": "Bild prüfen."}.get(req.match_info["command"])
            if self.channel is None or self.channel.readyState != "open" or command is None:
                return jresp({"ok": False}, 409)
            self.channel.send(json.dumps({"type": "turn.done", "turn": {"role": "user", "id": self._id("camera"),
                                                  "transcript": command, "end_ms": 400}}))
            return jresp({"ok": True})

        async def describe(req: web.Request) -> web.Response:
            checker = await asyncio.create_subprocess_exec("node", "--input-type=module", "-e",
                "import {cameraFrame} from './server/dist/src/video.js';"
                "import {readFileSync} from 'node:fs';cameraFrame(JSON.parse(readFileSync(0,'utf8')))",
                stdin=asyncio.subprocess.PIPE)
            await checker.communicate(await req.read())
            if checker.returncode:
                return jresp({"error": "invalid"}, 400)
            self.counters["snapshots"] += 1
            return jresp({"description": "Emulator-Testbild."})

        async def revoke(req: web.Request) -> web.Response:
            self.tokens.discard(req["token"])
            return jresp({"ok": True})

        app = web.Application(middlewares=[require_token])
        app.add_routes([
            web.get("/healthz", healthz), web.get("/state", state), web.post("/next-farewell", farewell), web.post("/next-delay", delayed),
            web.post("/benchmark/{mode:api|chatgpt}/{delay:0|1250|reject}", benchmark),
            web.post("/camera/{command}", camera_command), web.post("/v1/camera/describe", describe),
            web.post("/v1/pair", self.pair), web.delete("/v1/device", revoke),
            web.get("/v1/bootstrap", self.bootstrap), web.post("/v1/session", self.session), web.post("/v1/connection", self.session),
            web.get("/v1/threads", self.threads_list), web.post("/v1/dispatch", self.dispatch),
            web.get("/v1/thread", self.thread_detail), web.get("/v1/messages", self.messages), web.post("/v1/interrupt", self.interrupt),
        ])
        from emulator_mcp import mount
        mount(app, self.counters)
        app.on_shutdown.append(self.shutdown)
        return app


def main() -> None:
    p = argparse.ArgumentParser(description="Offline synthetic Purple Prompt peer for Android emulator CI")
    p.add_argument("--port", type=int, default=19131)
    p.add_argument("--host-candidate", default="10.0.2.2")
    args = p.parse_args()
    try:
        ipaddress.IPv4Address(args.host_candidate)
    except ValueError:
        p.error("--host-candidate must be a valid IPv4 address")
    if not (1 <= args.port <= 65535):
        p.error("--port must be between 1 and 65535")
    web.run_app(
        EmulatorPeer(args.host_candidate).app(), host="127.0.0.1", port=args.port, access_log=None,
        print=lambda _: print(f"emulator-peer ready on http://127.0.0.1:{args.port} (host-candidate={args.host_candidate})", flush=True),
    )


if __name__ == "__main__":
    main()
