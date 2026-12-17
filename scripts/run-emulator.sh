#!/usr/bin/env bash
# Run only on a disposable Linux CI runner with KVM and the Android SDK.
set -euo pipefail
: "$ANDROID_HOME"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/emulator:$PATH"
export ANDROID_SERIAL=emulator-5554
image='system-images;android-35;google_apis;x86_64'
apk='android/app/build/outputs/apk/debug/app-debug.apk'
mkdir -p android/app/build/emulator
test -s "$apk"
test -w /dev/kvm
sdkmanager --install 'emulator' "$image" >/dev/null
echo no | avdmanager create avd --name T3Talk_CI --package "$image" --device pixel_6 >/dev/null
adb start-server
python scripts/emulator-peer.py >android/app/build/emulator/peer.log 2>&1 &
peer=$!
emulator -avd T3Talk_CI -port 5554 -no-boot-anim -no-window -no-snapshot -no-audio \
  -gpu swiftshader_indirect -camera-front none -camera-back none -cores 2 -memory 2048 \
  >android/app/build/emulator/avd.log 2>&1 &
avd=$!
trap 'kill "$avd" "$peer" 2>/dev/null || true' EXIT
timeout 240 bash -c 'until adb shell getprop sys.boot_completed 2>/dev/null | grep -q 1; do sleep 2; done'
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
curl -fsS --retry 4 --retry-connrefused http://127.0.0.1:19131/healthz >/dev/null
python scripts/emulator-test.py "$apk"
