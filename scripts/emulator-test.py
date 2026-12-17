#!/usr/bin/env python3
"""Exercise the installed app on a disposable Android emulator with the local synthetic peer."""
import json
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
    tap("Gespräch starten")
    wait_state("started")
    wait_state("receivedAudio", 5)
    wait_state("answered")
    assert counters()["dispatches"] == 1, "Duplicate T3 dispatch"
    shot("listening")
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
    shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(2)
    print(shell("cmd", "voiceinteraction", "show"))
    wait_state("started", 2)
    wait_state("answered", 2)
    assert counters()["dispatches"] == 2, "Unexpected dispatch after assistant launch"
    info = shell("dumpsys", "activity", "services", PACKAGE)
    assert "CallService" in info and "isForeground=true" in info, "No microphone foreground service"
    shot("assistant")
    tap("Auflegen")
    wait_state("closed", 2)
    # Reopen the assistant without restarting the process or touching the launcher.
    print(shell("cmd", "voiceinteraction", "show"))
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
    print(shell("cmd", "voiceinteraction", "show"))
    wait_state("started", 4)
    wait_state("answered", 4)
    assert counters()["dispatches"] == 4, "Duplicate jobs after assistant reentry"
    tap("Auflegen")
    wait_state("closed", 4)
    print("Android assistant, overlay and native WebRTC passed:", counters())


if __name__ == "__main__":
    try:
        exercise(Path(sys.argv[1]))
    except Exception:
        if OUT.exists():
            shot("failure")
            (OUT / "device.log").write_text(adb("logcat", "-d", "-t", "1500"))
            for name in ("role", "voiceinteraction", "activity"):
                (OUT / (name + ".txt")).write_text(shell("dumpsys", name, check=False)[:180000])
            try:
                print(counters())
            except OSError:
                pass
        raise
