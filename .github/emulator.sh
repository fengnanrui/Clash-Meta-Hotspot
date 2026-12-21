#!/usr/bin/env bash
set -euo pipefail
export PATH="$ANDROID_HOME/emulator:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
export ANDROID_SERIAL=emulator-5554
image='system-images;android-35;google_apis;x86_64'
sudo chmod 666 /dev/kvm
sdkmanager 'emulator' 'platform-tools' "$image"
# Recent command-line tools and the emulator can default to different AVD roots.
export ANDROID_AVD_HOME="$RUNNER_TEMP/avd"
mkdir -p "$ANDROID_AVD_HOME"
device="$ANDROID_AVD_HOME/HotspotCI.avd"
echo no | avdmanager create avd -n HotspotCI -k "$image" --path "$device" --force
test -s "$device/config.ini"
printf 'avd.ini.encoding=UTF-8\npath=%s\ntarget=android-35\n' "$device" > "$ANDROID_AVD_HOME/HotspotCI.ini"
emulator -list-avds | grep -Fx HotspotCI
emulator -avd HotspotCI -port 5554 -no-window -no-audio -gpu swiftshader \
    -no-snapshot -no-boot-anim -no-metrics > "$RUNNER_TEMP/emulator.log" 2>&1 &
pid=$!
trap 'adb emu kill || true' EXIT
for _ in {1..120}; do
    if ! kill -0 "$pid" 2>/dev/null; then tail -60 "$RUNNER_TEMP/emulator.log"; exit 1; fi
    if [[ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then break; fi
    sleep 2
done
if [[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" != 1 ]]; then
    tail -60 "$RUNNER_TEMP/emulator.log"
    exit 1
fi
adb root
adb wait-for-device
adb shell getprop ro.product.cpu.abilist
adb shell input keyevent 82
python3 -u .github/smoke.py previous/*.apk dist/*.apk
