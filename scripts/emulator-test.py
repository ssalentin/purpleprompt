#!/usr/bin/env python3
"""Exercise the installed app on a disposable Android emulator with the local synthetic peer."""
import argparse
import json
import math
import os
import re
import shlex
import statistics
import subprocess
import time
import urllib.request
from pathlib import Path

PACKAGE = "dev.t3talk.debug"
ROLE = "android.app.role.ASSISTANT"
ACTIVITY = PACKAGE + "/dev.t3talk.Launcher"
BASE = "http://127.0.0.1:19131"
PAIR_URL = "t3talk://pair?server=http%3A%2F%2F127.0.0.1%3A19131&code=emu_only_1234567890"
PROJECT = "Android Builds"
PERMISSIONS = ("RECORD_AUDIO", "POST_NOTIFICATIONS", "BLUETOOTH_CONNECT")
REQUIRED_STAGES = (
    "request", "service", "offer", "answer", "ready",
    "capture", "userEnd", "dispatch", "accepted", "result",
)
SUMMARY_ORDER = (
    "request", "service", "audioFocus", "native", "library", "factory",
    "offer", "capture", "answer", "dtls", "ready", "upload", "caughtUp",
    "delegate", "userEnd", "dispatch", "accepted", "result",
    "endToDispatch", "acceptedToResult", "captureVsAnswer",
)
SERIAL = os.environ.get("ANDROID_SERIAL", "")
OUT = Path("android/app/build/emulator")


def adb(*args, binary=False, check=True, timeout=60):
    done = subprocess.run(["adb", "-s", SERIAL, *args], stdout=subprocess.PIPE,
                          timeout=timeout, check=check)
    return done.stdout if binary else done.stdout.decode(errors="replace").strip()


def shell(*args, check=True, timeout=60):
    return adb("shell", shlex.join(args), check=check, timeout=timeout)


def until(label, predicate, timeout=30):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        result = predicate()
        if result:
            print("PASS", label, flush=True)
            return result
        time.sleep(.5)
    raise RuntimeError("Timed out: " + label)


def counters():
    with urllib.request.urlopen(BASE + "/state", timeout=4) as response:
        return json.load(response)


def arm_peer(path):
    with urllib.request.urlopen(BASE + path, data=b"", timeout=4) as response:
        assert json.load(response)["ok"]


def read_timing(mode="chatgpt"):
    trace = shell("dumpsys", "activity", "service", PACKAGE + "/dev.t3talk.CallService", "timing")
    line = next((s for s in trace.splitlines() if "voiceTimingMs " in s), "")
    assert line, "Missing voiceTimingMs in CallService dump: " + trace[:300]
    timing = {k: int(v) for k, v in re.findall(r"(\w+)=(\d+)", line)}
    for stage in REQUIRED_STAGES:
        if stage == "userEnd" and mode == "api":  # The API has no Codex turn.done.
            continue
        assert stage in timing, "Missing " + stage + " in " + line
    if "userEnd" in timing:
        timing["endToDispatch"] = timing["dispatch"] - timing["userEnd"]
    timing["pressToReady"] = timing["ready"] - timing["request"]
    timing["pressToMic"] = timing["capture"] - timing["request"]
    timing["acceptedToResult"] = timing["result"] - timing["accepted"]
    return timing


def wait_state(key, count=1, timeout=30, save=True, mode="chatgpt"):
    until(key, lambda: counters().get(key, 0) >= count, timeout)
    if key == "answered":
        timing = read_timing(mode)
        print("Timing ms", count, json.dumps(timing), flush=True)
        if save:
            (OUT / f"timing-{count}.json").write_text(json.dumps(timing, indent=2))
        return timing


ALTERNATES = {"Bereit": "Ready", "Hauptthread fortsetzen": "Continue main thread", "1 fertig": "1 done",
              "Frontkamera einschalten": "Turn on front camera", "Mit Sprache und Taste": "Voice and touch",
              "Frontkamera · Live": "Front camera · Live", "Rückkamera · Live": "Rear camera · Live",
              "Kamera wechseln": "Switch camera", "Kamera aus": "Camera off",
              "Projekt und Thread wählen": "Choose project and thread",
              "Offene Threads": "Open threads", "Alle Projekte": "All projects",
              "Zurück zu " + PROJECT: "Return to " + PROJECT,
              "Kopplungslink einfügen": "Paste pairing link",
              "Mit diesem Server verbinden": "Pair with this server",
              "Purple Prompt einrichten": "Set up Purple Prompt", "MCP-Adresse einfügen": "Paste MCP URL",
              "Im Browser anmelden": "Continue in browser"}


def locate(label, click=False):
    result = shell("am", "instrument", "-w", "-e", "label", label,
                   "-e", "alternate", ALTERNATES.get(label, label),
                   "-e", "click", str(click).lower(), "dev.t3talk.probe/.WindowProbe")
    match = re.search(r"center=(\d+),(\d+)", result)
    if match:
        return match.groups()
    if "center=absent" not in result:
        raise RuntimeError("UI probe failed: " + result[:500])


def single_task():
    dump = shell("dumpsys", "activity", "activities")
    instances = set(re.findall(r"ActivityRecord\{(\w+) [^}\n]*?dev\.t3talk\.debug/[^ }]*?(?:MainActivity|Launcher|Assistant) t(\d+)", dump))
    (OUT / "tasks.txt").write_text(dump[:240000])
    assert len(instances) == 1, f"Expected exactly one Talk activity: {instances}"
    print("PASS one activity in one Android task", flush=True)


def tap(label, timeout=40):
    x, y = until("visible " + label, lambda: locate(label), timeout)
    shell("input", "tap", x, y)


def activate(label):
    # Use the actual accessibility action while SystemUI’s clipboard preview is on top.
    until("activate " + label, lambda: locate(label, click=True), 40)


def shot(name):
    (OUT / (name + ".png")).write_bytes(adb("exec-out", "screencap", "-p", binary=True))


def grant_permissions():
    for permission in PERMISSIONS:
        shell("pm", "grant", PACKAGE, "android.permission." + permission)


def start_launcher():
    result = shell("am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.MAIN",
                   "-c", "android.intent.category.LAUNCHER")
    assert "Status: ok" in result, "The launcher did not start"


def unpaired_launcher():
    # Wait for the first frame *before* opening the clipboard helper. Otherwise two
    # different activities can start and finish in the same first-boot transition.
    start_launcher()
    if not locate("Purple Prompt einrichten"):
        shot("first-launch")
        # A fresh system image may still be settling the display size. Diagnose
        # the actual window before a single cold restart on the disposable AVD.
        activity = shell("dumpsys", "activity", "top", check=False)
        (OUT / "first-launch.txt").write_text(activity[:120000])
        assert counters()["paired"] == 0 and not adb("logcat", "-b", "crash", "-d").strip(), "Cold start crashed"
        shell("am", "force-stop", PACKAGE)
        start_launcher()
    until("unpaired app visible before clipboard setup", lambda: locate("Purple Prompt einrichten"))
    shot("welcome")


def pair_phone(expected_paired=1, timeout=40):
    # A custom scheme resolves through the exposed alias; require the real confirmation button.
    shell("am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.VIEW", "-d", PAIR_URL)
    tap("Mit diesem Server verbinden", timeout)
    wait_state("paired", expected_paired, timeout)
    until("ready", lambda: locate("Bereit"), timeout)


def select_project(name=PROJECT, timeout=40):
    tap("Einstellungen", timeout)
    tap("Standardprojekt", timeout)
    tap(name, timeout)
    tap("Schließen", timeout)
    until("chosen project on home screen", lambda: locate(name), timeout)


def assistant_key():
    # Exercise Android's normal input policy. The shell's "voiceinteraction show" command
    # requires a privileged permission missing on current Google APIs images.
    if "--duration" in shell("input", "help", check=False):
        shell("input", "keyevent", "--duration", "1250", "KEYCODE_POWER")
        print("Long-pressed the power key", flush=True)
    else:
        shell("input", "keyevent", "KEYCODE_ASSIST")
        print("Invoked dedicated assistant key", flush=True)


def measure():
    # The synthetic peer sends a continuous, fixed-amplitude 440 Hz tone.
    samples = []
    for _ in range(12):
        result = shell("dumpsys", "activity", "service", PACKAGE + "/dev.t3talk.CallService", "tone")
        found = re.search(r"testRms=([0-9.Ee+-]+)", result)
        if found and float(found[1]) > 0.001:
            samples.append(float(found[1]))
        time.sleep(.09)
        if len(samples) >= 7:
            break
    if not samples:
        raise RuntimeError("Could not measure the emulator test tone. Build with -PtalkUiProbe.")
    return statistics.median(samples)


def video_stats():
    report = shell("dumpsys", "activity", "service", PACKAGE + "/dev.t3talk.CallService", "timing")
    print(next((line for line in report.splitlines() if "videoCounters" in line), "no camera counters"), counters(), flush=True)


def test_camera():
    # Exercise the production aperture and secure surface. The rest of the suite
    # disables system animations for predictable audio and activity timings.
    shell("settings", "put", "global", "animator_duration_scale", "1")
    before = counters()
    assert before["videoOffers"] == 1, "The emulator did not negotiate H.264"
    assert before["videoFrames"] == before["snapshots"] == 0, "Frames sent before consent"
    shell("pm", "grant", PACKAGE, "android.permission.CAMERA")
    tap("Frontkamera einschalten")
    until("camera consent", lambda: locate("Mit Sprache und Taste"))
    shot("camera-consent")
    assert counters()["videoFrames"] == 0, "OS permission alone must not start capture"
    tap("Mit Sprache und Taste")
    until("front camera transmitting", lambda: locate("Frontkamera · Live"), 25)
    shot("camera-active")
    video_stats()
    assert counters()["snapshots"] == 0
    arm_peer("/camera/check")
    wait_state("snapshots", 1, 15)
    wait_state("videoFrames", 3, 12)
    video_stats()
    arm_peer("/camera/flip")
    until("rear camera transmitting", lambda: locate("Rückkamera · Live"), 25)
    wait_state("videoFrames", counters()["videoFrames"] + 3)
    tap("Kamera wechseln")
    until("front camera resumed", lambda: locate("Frontkamera · Live"), 25)
    arm_peer("/camera/off")
    until("voice stopped video", lambda: locate("Frontkamera einschalten"))
    time.sleep(.8)
    stopped = counters()
    time.sleep(1.0)
    summary = counters()
    assert summary["videoFrames"] == stopped["videoFrames"], "Camera did not stop"
    assert summary["receivedAudio"] > stopped["receivedAudio"], "Audio stopped with camera"
    assert summary["started"] == summary["dispatches"] == summary["snapshots"] == 1
    arm_peer("/camera/on")
    until("voice restarted video", lambda: locate("Frontkamera · Live"), 25)
    shell("settings", "put", "global", "animator_duration_scale", "0")
    print("PASS video, JPEG validation, switch and hands-free stop", summary["videoFrames"], flush=True)


def test_gain():
    reference = measure()
    for db in (6, 3, 0):
        tap("Einstellungen")
        tap("Audio-Boost")
        tap(f"+{db} dB" if db else "Aus")
        tap("Schließen")
        gain = 20 * math.log10(measure() / reference)
        print(f"Native receive gain for +{db} dB measured {gain:.2f} dB", flush=True)
        assert abs(db - gain) < 1.15, "Receive gain out of range"
    assert counters()["started"] == 1, "Audio preference caused a second WebRTC call"


def exercise(apk):
    if not re.fullmatch(r"emulator-\d+", SERIAL) or shell("getprop", "ro.kernel.qemu") != "1":
        raise RuntimeError("Requires an emulator, never a physical or network device")
    if not adb("emu", "avd", "name").startswith("PurplePrompt_CI"):
        raise RuntimeError("Use a disposable emulator named PurplePrompt_CI")
    OUT.mkdir(parents=True, exist_ok=True)
    adb("logcat", "-c")
    adb("reverse", "tcp:19131", "tcp:19131")
    print(adb("install", "-r", "android/probe/build/outputs/apk/debug/probe-debug.apk"))
    print(adb("install", "-r", "-g", str(apk)))
    shell("pm", "clear", PACKAGE)
    grant_permissions()
    unpaired_launcher()
    # Exercise setup using the same fragment link as the release installer.
    probe = "dev.t3talk.probe"
    shell("am", "start", "-W", "-n", probe + "/.Setup", "-a", probe + ".COPY_PAIR")
    start_launcher()
    activate("Purple Prompt einrichten")
    activate("Kopplungslink einfügen")
    assert counters()["paired"] == 0, "Opening a link must not silently pair a phone"
    activate("Mit diesem Server verbinden")
    wait_state("paired", 1)
    until("ready", lambda: locate("Bereit"), 40)
    shot("ready")
    single_task()
    # Select a different project from the server default through the actual settings UI.
    # Only this project contributes to the peer's mainLaunches / mainResumes counters.
    select_project()
    tap("Gespräch starten")
    wait_state("started")
    wait_state("receivedAudio", 5)
    wait_state("answered")
    assert counters()["dispatches"] == 1, "Duplicate T3 dispatch"
    shot("listening")
    gain_failure = None
    try:
        test_gain()
    except Exception as error:
        # Keep independent role and overlay coverage even when an audio assertion fails.
        gain_failure = error
        print("Audio verification failed:", error, flush=True)
        shot("gain-error")
        if locate("Schließen"):
            shell("input", "keyevent", "KEYCODE_BACK")
    test_camera()
    tap("Stummschalten")
    wait_state("muted")
    tap("Mikrofon einschalten")
    wait_state("resumed")
    until("unmute keeps camera off", lambda: locate("Frontkamera einschalten"))
    tap("Auflegen")
    wait_state("closed")
    until("stopped", lambda: locate("Gespräch starten"))
    # The OS enforces ordinary assistant qualification. Never enable the qualification bypass.
    shell("cmd", "role", "add-role-holder", "--user", "0", ROLE, PACKAGE)
    until("assistant selected",
          lambda: "dev.t3talk.TalkAssistant" in shell("settings", "get", "secure", "voice_interaction_service"))
    shell("settings", "put", "global", "power_button_long_press", "5")
    shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(2)
    assistant_key()
    wait_state("started", 2)
    wait_state("answered", 2)
    assert counters()["dispatches"] == 2, "Unexpected dispatch after assistant launch"
    info = shell("dumpsys", "activity", "services", PACKAGE)
    assert "CallService" in info and "isForeground=true" in info, "No microphone foreground service"
    shot("assistant")
    tap("Auflegen")
    wait_state("closed", 2)
    # Reopen the assistant without restarting the process or touching the launcher.
    assistant_key()
    wait_state("started", 3)
    wait_state("answered", 3)
    tap("Vollbild")
    until("expanded", lambda: locate("Kompakt anzeigen"))
    shot("expanded")
    single_task()
    shell("appops", "set", PACKAGE, "SYSTEM_ALERT_WINDOW", "allow")
    tap("Kompakt anzeigen")
    until("overlay after minimize", lambda: locate("Vollbild"))
    shot("overlay")
    tap("Vollbild")
    until("return to call", lambda: locate("Kompakt anzeigen"))
    single_task()
    assert counters()["started"] == 3 and counters()["closed"] == 2, "View switch restarted WebRTC"
    shell("input", "keyevent", "KEYCODE_HOME")
    until("cross-app call controls", lambda: locate("Auflegen"))
    tap("Auflegen")
    wait_state("closed", 3)
    assistant_key()
    wait_state("started", 4)
    wait_state("answered", 4)
    assert counters()["dispatches"] == 4, "Duplicate jobs after assistant reentry"
    tap("Auflegen")
    wait_state("closed", 4)
    # Exercise Android package replacement with the same signing identity. No grant,
    # role command, reset, forced startup of the assistant or fresh pairing after this.
    assert "Success" in adb("install", "-r", str(apk)), "APK replacement failed"
    start_launcher()
    until("pairing survives signed reinstall", lambda: locate("Bereit"), 60)
    until("default project survives reinstall", lambda: locate(PROJECT))
    until("main thread restored", lambda: locate("Hauptthread fortsetzen"))
    assert counters()["paired"] == 1, "Reinstall required a second pairing"
    single_task()
    until("assistant role kept after reinstall",
          lambda: "dev.t3talk.TalkAssistant" in shell("settings", "get", "secure", "voice_interaction_service"))
    assistant_key()
    wait_state("started", 5, 60)
    wait_state("answered", 5)
    until("foreground app owns the call", lambda: locate("Kompakt anzeigen"))
    assert not locate("Vollbild"), "Extra compact window above full screen"
    single_task()
    shot("foreground")
    tap("Auflegen")
    wait_state("closed", 5)
    assert counters()["dispatches"] == 5 and counters()["started"] == 5, "Duplicate after update"
    assert counters()["mainLaunches"] == 1 and counters()["mainResumes"] == 4, "Expected one persistent project thread"
    until("ready for voice hangup", lambda: locate("Gespräch starten"))
    arm_peer("/next-farewell")
    tap("Gespräch starten")
    wait_state("started", 6)
    shell("dumpsys", "activity", "service", PACKAGE + "/dev.t3talk.CallService", "nextOpeningAudio")
    wait_state("closed", 6)
    tail = counters()["goodbyeTailMs"]
    print(f"Android closed {tail} ms after the end of the delayed test tone", flush=True)
    assert 550 <= tail <= 4300, "Reply cut short or waited for a fallback timeout"
    assert counters()["dispatches"] == 5, "A goodbye was forwarded to T3"
    single_task()
    until("ready for delayed join", lambda: locate("Gespräch starten"))
    arm_peer("/next-delay")
    tap("Gespräch starten")
    wait_state("started", 7)
    wait_state("answered", 6)
    timing = json.loads((OUT / "timing-6.json").read_text())
    assert timing["capture"] + 500 < timing["answer"], "Did not listen before the delayed SDP answer"
    assert timing["ready"] <= timing["upload"] <= timing["caughtUp"], "Incorrect capture gate timing"
    assert timing["caughtUp"] - timing["ready"] < 1100, "Permanent audio backlog"
    evidence = counters()
    assert evidence["opening"] == [760, 1180], "Missing or duplicated opening notes: " + repr(evidence)
    assert all(3 <= evidence[k] <= 12 for k in ("openingLow", "openingHigh")), "Truncated opening audio"
    print("Both early tones arrived once in order, then live audio caught up", flush=True)
    tap("Auflegen")
    wait_state("closed", 7)
    tap("1 fertig")
    tap("Android-Build prüfen")
    until("native Markdown heading", lambda: locate("Buildbericht"))
    until("Markdown table body", lambda: locate("Bestanden"))
    shot("markdown")
    tap("Verlauf")
    until("rendered history text", lambda: locate("Testprotokoll"))
    until("copyable code block", lambda: locate("Code kopieren"))
    shot("thread-history")
    tap("Schließen")
    # Switch the destination from the single project/thread selector without starting a call.
    tap("Projekt und Thread wählen")
    tap("Offene Threads")
    until("global thread picker", lambda: locate("Alle Projekte"))
    until("alternative thread", lambda: locate("Design besprechen"))
    shot("open-threads")
    tap("Design besprechen")
    until("temporary destination", lambda: locate("Design besprechen"))
    tap("Projekt und Thread wählen")
    tap("Zurück zu " + PROJECT)
    until("main thread still selected", lambda: locate("Hauptthread fortsetzen"))
    assert counters()["started"] == 7 and counters()["dispatches"] == 6, "Picker started work"
    if gain_failure:
        raise gain_failure
    print("Android assistant, overlay and native WebRTC passed:", counters())


def direct_voice(apk):
    # The speech providers, fake browser, OAuth issuer and tool responses live outside
    # Purple Prompt. Exercise Android’s real recognition and synthesis IPC with two scripted turns.
    probe = "dev.t3talk.probe"
    assert "Success" in shell("pm", "clear", PACKAGE)
    grant_permissions()
    shell("pm", "grant", probe, "android.permission.RECORD_AUDIO")
    shell("settings", "put", "secure", "voice_recognition_service", probe + "/.Recognition")
    shell("settings", "put", "secure", "tts_default_synth", probe)
    assert shell("settings", "get", "secure", "tts_default_synth") == probe
    assert probe in shell("cmd", "package", "query-services", "--brief", "--query-flags", "65536",
                          "-a", "android.intent.action.TTS_SERVICE"), "Missing selectable Android TTS provider"
    shell("am", "start", "-W", "-n", probe + "/.Setup", "-a", probe + ".COPY")
    start_launcher()
    activate("Purple Prompt einrichten")
    activate("MCP-Adresse einfügen")
    activate("Im Browser anmelden")
    wait_state("approved", timeout=50)
    wait_state("directCatalog")
    until("signed in directly with Android speech", lambda: locate("Telescopes"))
    shot("direct")
    before = counters()
    tap("Gespräch starten")
    wait_state("greeting")
    wait_state("listening")
    wait_state("spoken")
    wait_state("listening", 2)
    wait_state("farewell")
    time.sleep(1.7)
    until("native farewell closed call", lambda: locate("Gespräch starten"))
    after = counters()
    assert after["directWrites"] == 0 and after["directReads"] > before["directReads"]
    assert after["started"] == before["started"] and after["directToken"] == 1
    assert "Success" in adb("install", "-r", str(apk))
    start_launcher()
    wait_state("directCatalog", 2)
    until("OAuth sign-in survives APK update", lambda: locate("Telescopes"))
    assert counters()["directToken"] == 1
    print("PASS direct MCP sign-in, speech services, thread count, goodbye and reinstall", flush=True)


def package_version():
    dump = shell("dumpsys", "package", PACKAGE)
    name = re.search(r"versionName=([^\s]+)", dump)
    code = re.search(r"versionCode=(\d+)", dump)
    return {
        "versionName": name[1] if name else "unknown",
        "versionCode": int(code[1]) if code else 0,
    }


def install_and_prepare(target_apk, label, timeout=90):
    adb("reverse", "tcp:19131", "tcp:19131")
    out = adb("install", "-r", "-d", str(target_apk), timeout=timeout)
    assert "Success" in out, f"APK replacement (-r -d) failed for {label}: {out}"
    info = package_version()
    print(f"Installed {label}: {info['versionName']} (versionCode={info['versionCode']})", flush=True)
    start_launcher()
    end = time.monotonic() + timeout
    relaunched = False
    while time.monotonic() < end:
        if locate("Bereit"):
            break
        if locate("Handy koppeln"):
            grant_permissions()
            pair_phone(counters()["paired"] + 1, timeout=60)
            break
        if pos := locate("Erneut versuchen"):
            shell("input", "tap", *pos)
            continue
        if not relaunched and end - time.monotonic() < timeout - 15:
            relaunched = True
            start_launcher()
    else:
        raise RuntimeError(f"Timed out waiting for {label} ready state after install")
    if not locate(PROJECT):
        select_project(PROJECT, timeout=60)
    until(f"{label} ready to start call", lambda: locate("Gespräch starten"), 60)
    return info


def run_call_cycle(label, mode, timeout=60):
    x, y = until(f"{label} idle", lambda: locate("Gespräch starten"), timeout)
    # Identical think time for both APKs, independent of ticket readiness or failure.
    before = counters()
    time.sleep(2.2)
    state = counters()
    assert before["started"] == state["started"] == state["closed"], "A call started before the tap"
    assert before["receivedAudio"] == state["receivedAudio"] and before["videoFrames"] == state["videoFrames"]
    shell("input", "tap", x, y)
    wait_state("started", state["started"] + 1, timeout)
    raw = wait_state("answered", state["answered"] + 1, timeout, save=False, mode=mode)
    live = counters()
    assert live["dispatches"] == state["dispatches"] + 1, f"Unexpected dispatch count in {label}"
    assert live["receivedAudio"] > state["receivedAudio"] and live["videoFrames"] == state["videoFrames"]
    assert live["instantStarts"] - state["instantStarts"] == int("instant" in raw)
    assert live["sessions"] - state["sessions"] == int("instant" not in raw)
    assert live["started"] == state["started"] + 1 and live["earlyCommands"] == 0
    tap("Auflegen", timeout)
    wait_state("closed", state["closed"] + 1, timeout)
    until(f"{label} stopped", lambda: locate("Gespräch starten"), timeout)
    time.sleep(0.35)
    sample = dict(raw)
    sample["captureVsAnswer"] = sample["capture"] - sample["answer"]
    return sample


def check_instant():
    # Exercise refusal, cancellation on backgrounding, a fresh ticket and real media.
    for delay, counter in [("reject", "rejected"), ("0", "tickets")]:
        shell("am", "force-stop", PACKAGE)
        arm_peer("/benchmark/api/" + delay)
        state = counters()
        start_launcher()
        wait_state(counter, state[counter] + 1)
        if delay == "0":
            shell("input", "keyevent", "KEYCODE_HOME")
            until("idle app backgrounded", lambda: PACKAGE not in shell("dumpsys", "activity", "top").split("ACTIVITY ")[-1][:120])
            count = counters()["tickets"]
            start_launcher()
            wait_state("tickets", count + 1)
        assert counters()["started"] == state["started"]
        mic = shell("cmd", "appops", "get", PACKAGE, "RECORD_AUDIO")
        assert "running" not in mic.lower(), "Microphone opened before Start"
        sample = run_call_cycle("ticket-" + delay, "api")
        assert ("instant" in sample) == (delay == "0"), sample
    print("PASS ticket refusal, foreground lifetime, silent standby and single activation", flush=True)


def summarize_timings(samples):
    if not samples:
        return {}
    common = set(samples[0]).intersection(*(s.keys() for s in samples[1:]))
    ordered = [k for k in SUMMARY_ORDER if k in common] + sorted(k for k in common if k not in SUMMARY_ORDER)
    out = {}
    for key in ordered:
        vals = [s[key] for s in samples if isinstance(s.get(key), (int, float))]
        if len(vals) != len(samples):
            continue
        out[key] = {
            "n": len(vals),
            "median": round(statistics.median(vals), 1),
            "mean": round(statistics.fmean(vals), 1),
            "stdev": round(statistics.stdev(vals), 1) if len(vals) > 1 else 0.0,
            "min": min(vals),
            "max": max(vals),
        }
    return out


def write_comparison_evidence(meta, warmups, samples, runs, schedule, mode, delay):
    reports = {}
    for variant in ("before", "after"):
        reports[variant] = {
            "variant": variant,
            **meta.get(variant, {}),
            "mode": mode, "delayMs": delay,
            "warmupCycles": len(warmups[variant]),
            "measuredCycles": len(samples[variant]),
            "summary": summarize_timings(samples[variant]),
            "warmups": warmups[variant],
            "samples": samples[variant],
        }
    delta = {}
    for stage, b_stat in reports["before"]["summary"].items():
        a_stat = reports["after"]["summary"].get(stage)
        if a_stat is not None:
            delta[stage] = {
                "beforeMedian": b_stat["median"],
                "afterMedian": a_stat["median"],
                "medianDeltaMs": round(a_stat["median"] - b_stat["median"], 1),
                "medianReductionPct": round(100 * (1 - a_stat["median"] / b_stat["median"]), 2)
                    if b_stat["median"] > 0 else None,
                "beforeMean": b_stat["mean"],
                "afterMean": a_stat["mean"],
                "meanDeltaMs": round(a_stat["mean"] - b_stat["mean"], 1),
            }
    combined = {
        "mode": mode, "delayMs": delay, "requestDelayMs": 80, "idleBeforeTapMs": 2200,
        "warmupCyclesPerBlock": 1,
        "schedule": schedule,
        "before": reports["before"],
        "after": reports["after"],
        "delta": delta,
        "runs": runs,
    }
    (OUT / f"timing-comparison-{mode}-{delay}.json").write_text(json.dumps(combined, indent=2))
    return combined


def compare_apks(before_apk, after_apk, mode, delay, cycles_per_block=3):
    assert cycles_per_block >= 3, "Require at least 6 measured cycles per APK"
    for candidate in (before_apk, after_apk):
        if not candidate.is_file() or candidate.stat().st_size == 0:
            raise RuntimeError(f"Comparison APK missing or empty: {candidate}")
    until("idle before A/B comparison", lambda: locate("Gespräch starten"), 60)
    time.sleep(0.35)
    meta = {"before": {}, "after": {}}
    if before_sha := os.environ.get("COMPARISON_SHA", "").strip():
        meta["before"]["commit"] = before_sha
    if after_sha := os.environ.get("CURRENT_SHA", "").strip():
        meta["after"]["commit"] = after_sha
    warmups = {"before": [], "after": []}
    samples = {"before": [], "after": []}
    runs = []
    # ABBA balances monotonic drift. Reinstall and warm up even at the B/B boundary.
    plan = [(variant, before_apk if variant == "before" else after_apk, cycles_per_block)
            for variant in ("before", "after", "after", "before")]
    schedule = [
        {"slot": idx + 1, "variant": variant, "measuredCycles": count}
        for idx, (variant, _, count) in enumerate(plan)
    ]
    report = None
    try:
        for slot, (variant, target_apk, count) in enumerate(plan, start=1):
            shell("am", "force-stop", PACKAGE)
            arm_peer(f"/benchmark/{mode}/{delay}")
            info = install_and_prepare(target_apk, f"{variant}-b{slot}")
            meta[variant].update(info)
            warm = run_call_cycle(f"{variant}-b{slot}-warmup", mode)
            warmups[variant].append(warm)
            for cycle in range(1, count + 1):
                measured = run_call_cycle(f"{variant}-b{slot}-c{cycle}", mode)
                samples[variant].append(measured)
                runs.append({
                    "slot": slot,
                    "variant": variant,
                    "cycleInBlock": cycle,
                    "sampleIndex": len(samples[variant]),
                    "timing": measured,
                })
    finally:
        if samples["before"] or samples["after"]:
            report = write_comparison_evidence(meta, warmups, samples, runs, schedule, mode, delay)
    assert all(len(group) == 2 * cycles_per_block for group in samples.values()), "Incomplete A/B sample count"
    key_stages = ("pressToReady", "pressToMic", "offer", "answer")
    highlights = {k: report["delta"][k] for k in key_stages if report and k in report["delta"]}
    print(f"A/B timing comparison {mode} +{delay} ms", json.dumps(highlights), flush=True)


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description="Exercise Purple Prompt on a disposable Android emulator.")
    parser.add_argument("apk", type=Path, help="Primary debug APK built with -PtalkUiProbe")
    parser.add_argument("comparison", nargs="?", type=Path,
                        help="Optional baseline debug APK built with -PtalkUiProbe for A/B timing comparison")
    return parser.parse_args(argv)


if __name__ == "__main__":
    args = parse_args()
    try:
        exercise(args.apk)
        check_instant()
        if args.comparison is not None:
            for delay in (0, 1250):
                for mode in ("chatgpt", "api"):
                    compare_apks(args.comparison, args.apk, mode, delay)
            assert "Success" in adb("install", "-r", str(args.apk))
        direct_voice(args.apk)
    except Exception:
        if OUT.exists():
            shot("failure")
            (OUT / "top.txt").write_text(shell("dumpsys", "activity", "top", check=False)[:120000])
            (OUT / "device.log").write_text(adb("logcat", "-d", "-t", "1500"))
            (OUT / "exit-info.txt").write_text(shell("dumpsys", "activity", "exit-info", PACKAGE, check=False)[:120000])
            (OUT / "crash.log").write_text(adb("logcat", "-b", "crash", "-d"))
            for name in ("role", "voiceinteraction", "activity", "window"):
                (OUT / (name + ".txt")).write_text(shell("dumpsys", name, check=False)[:180000])
            try:
                video_stats()
            except OSError:
                pass
        raise
