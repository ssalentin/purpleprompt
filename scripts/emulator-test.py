#!/usr/bin/env python3
"""Exercise the installed app on a disposable Android emulator with the local synthetic peer."""
import json
import math
import statistics
import os
import re
import shlex
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

PACKAGE = "dev.t3talk.debug"
ROLE = "android.app.role.ASSISTANT"
ACTIVITY = PACKAGE + "/dev.t3talk.Launcher"
BASE = "http://127.0.0.1:19131"
SERIAL = os.environ.get("ANDROID_SERIAL", "")
OUT = Path("android/app/build/emulator")


def adb(*args, binary=False, check=True):
    done = subprocess.run(["adb", "-s", SERIAL, *args], stdout=subprocess.PIPE,
                          timeout=45, check=check)
    return done.stdout if binary else done.stdout.decode(errors="replace").strip()


def shell(*args, check=True):
    return adb("shell", shlex.join(args), check=check)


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


def wait_state(key, count=1, timeout=30):
    until(key, lambda: counters().get(key, 0) >= count, timeout)
    if key == "answered":
        trace = shell("dumpsys", "activity", "service", PACKAGE + "/dev.t3talk.CallService", "timing")
        line = next(s for s in trace.splitlines() if "voiceTimingMs " in s)
        timing = {k: int(v) for k, v in re.findall(r"(\w+)=(\d+)", line)}
        for stage in ("request", "service", "offer", "answer", "ready", "capture", "userEnd", "dispatch", "result"):
            assert stage in timing, "Missing " + stage + " in " + line
        timing["endToDispatch"] = timing["dispatch"] - timing["userEnd"]
        timing["acceptedToResult"] = timing["result"] - timing["accepted"]
        print("Timing ms", count, json.dumps(timing), flush=True)
        (OUT / f"timing-{count}.json").write_text(json.dumps(timing, indent=2))


def locate(label):
    result = shell("am", "instrument", "-w", "-e", "label", label,
                   "dev.t3talk.probe/.WindowProbe")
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


def tap(label):
    x, y = until("visible " + label, lambda: locate(label), 40)
    shell("input", "tap", x, y)


def shot(name):
    (OUT / (name + ".png")).write_bytes(adb("exec-out", "screencap", "-p", binary=True))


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
    if not adb("emu", "avd", "name").startswith("T3Talk_CI"):
        raise RuntimeError("Use a disposable emulator named T3Talk_CI")
    OUT.mkdir(parents=True, exist_ok=True)
    adb("logcat", "-c")
    adb("reverse", "tcp:19131", "tcp:19131")
    print(adb("install", "-r", "android/probe/build/outputs/apk/debug/probe-debug.apk"))
    print(adb("install", "-r", "-g", str(apk)))
    shell("pm", "clear", PACKAGE)
    for permission in ["RECORD_AUDIO", "POST_NOTIFICATIONS", "BLUETOOTH_CONNECT"]:
        shell("pm", "grant", PACKAGE, "android.permission." + permission)
    # A custom scheme resolves through the exposed alias; require the real confirmation button.
    url = "t3talk://pair?server=http%3A%2F%2F127.0.0.1%3A19131&code=emu_only_1234567890"
    shell("am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.VIEW", "-d", url)
    tap("Mit diesem Server verbinden")
    wait_state("paired")
    until("ready", lambda: locate("Bereit"))
    shot("ready")
    single_task()
    # Select a different project from the server default through the actual settings UI.
    # Only this project contributes to the peer's mainLaunches / mainResumes counters.
    tap("Einstellungen")
    tap("Standardprojekt")
    tap("Android Builds")
    tap("Schließen")
    until("chosen project on home screen", lambda: locate("Android Builds"))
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
    tap("Stummschalten")
    wait_state("muted")
    tap("Mikrofon einschalten")
    wait_state("resumed")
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
    shell("am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.MAIN",
          "-c", "android.intent.category.LAUNCHER")
    until("pairing survives signed reinstall", lambda: locate("Bereit"), 60)
    until("default project survives reinstall", lambda: locate("Android Builds"))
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
    with urllib.request.urlopen(BASE + "/next-farewell", data=b"", timeout=4) as response:
        assert json.load(response)["ok"]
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
    with urllib.request.urlopen(BASE + "/next-delay", data=b"", timeout=4) as response:
        assert json.load(response)["ok"]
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
    if gain_failure:
        raise gain_failure
    print("Android assistant, overlay and native WebRTC passed:", counters())


if __name__ == "__main__":
    try:
        exercise(Path(sys.argv[1]))
    except Exception:
        if OUT.exists():
            shot("failure")
            (OUT / "device.log").write_text(adb("logcat", "-d", "-t", "1500"))
            for name in ("role", "voiceinteraction", "activity", "window"):
                (OUT / (name + ".txt")).write_text(shell("dumpsys", name, check=False)[:180000])
            try:
                print(counters())
            except OSError:
                pass
        raise
