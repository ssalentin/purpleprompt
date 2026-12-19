#!/usr/bin/env bash
# Run only on a disposable Linux CI runner with KVM and the Android SDK.
set -euo pipefail
: "$ANDROID_HOME"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/emulator:$PATH"
export ANDROID_SERIAL=emulator-5554
# Modern avdmanager and emulator disagree about the default XDG directory.
export ANDROID_USER_HOME="$HOME/.android"
export ANDROID_EMULATOR_HOME="$ANDROID_USER_HOME"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
mkdir -p "$ANDROID_AVD_HOME"
image='system-images;android-35;google_apis;x86_64'
apk='android/app/build/outputs/apk/debug/app-debug.apk'
comparison="${1:-}"
mkdir -p android/app/build/emulator
test -s "$apk"
if [ -n "$comparison" ]; then
  test -s "$comparison"
fi
test -w /dev/kvm
if ! sdkmanager --install 'emulator' "$image" >/dev/null; then
  # A truncated system-image download sometimes fails on hosted runners.
  # The test uses Android framework APIs only, so the API 35 AOSP image works too.
  if ! test -s "$ANDROID_HOME/system-images/android-35/google_apis/x86_64/system.img"; then
    image='system-images;android-35;default;x86_64'
    sdkmanager --install 'emulator' "$image" >/dev/null
  fi
fi
echo "Testing $image"
echo no | avdmanager create avd --name PurplePrompt_CI --package "$image" --device pixel_6
if ! test -s "$ANDROID_AVD_HOME/PurplePrompt_CI.ini"; then
  created=$(find "$HOME" -type f -name PurplePrompt_CI.ini -print -quit)
  test -n "$created" || { avdmanager list avd; exit 1; }
  export ANDROID_AVD_HOME
  ANDROID_AVD_HOME=$(dirname "$created")
fi
# The stock Pixel userdata request is larger than many hosted runners' free disk space.
config="$ANDROID_AVD_HOME/PurplePrompt_CI.avd/config.ini"
test -f "$config"
sed -i '/^disk.dataPartition.size[[:space:]]*=/d' "$config"
echo 'disk.dataPartition.size=2147483648' >>"$config"
emulator -list-avds | grep -Fx PurplePrompt_CI
adb start-server
python scripts/emulator-peer.py >android/app/build/emulator/peer.log 2>&1 &
peer=$!
# The stock emulated camera animates continuously. Give each lens a distinct
# still target so the test can verify which view reached the conversation.
front="$PWD/scripts/fixtures/camera-front.png"
rear="$PWD/scripts/fixtures/camera-rear.png"
test -s "$front" && test -s "$rear"
emulator -avd PurplePrompt_CI -port 5554 -no-boot-anim -no-window -partition-size 2048 -no-snapshot -no-audio \
  -gpu swiftshader_indirect -camera-front "imagefile:$front" -camera-back "imagefile:$rear" -cores 2 -memory 2048 \
  >android/app/build/emulator/avd.log 2>&1 &
avd=$!
trap 'kill "$avd" "$peer" 2>/dev/null || true' EXIT
until timeout 8 adb shell getprop sys.boot_completed 2>/dev/null | grep -q 1; do
  if ! kill -0 "$avd" 2>/dev/null || (( SECONDS > 450 )); then
    tail -40 android/app/build/emulator/avd.log
    exit 1
  fi
  sleep 2
done
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell wm size 720x1600
adb shell wm density 280
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
curl -fsS --retry 4 --retry-connrefused http://127.0.0.1:19131/healthz >/dev/null
# Preserve early process exits. The 1,500-line system log frequently wraps during first boot.
adb logcat -b crash -b main -b system -v threadtime 'AndroidRuntime:E' 'ActivityManager:I' 'HWUI:W' 'OpenGLRenderer:W' 'libc:F' 'DEBUG:F' 'org.webrtc.Logging:I' '*:S' >android/app/build/emulator/lifecycle.log 2>&1 &
logger=$!
trap 'kill "$logger" "$avd" "$peer" 2>/dev/null || true' EXIT
python scripts/emulator-test.py "$apk" ${comparison:+"$comparison"}
