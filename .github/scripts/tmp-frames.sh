#!/usr/bin/env bash
# Temporary. Run only on a disposable hosted runner, with base/ and head/ built.
set -euo pipefail

port=5556
export ANDROID_SERIAL="emulator-$port"
output="$RUNNER_TEMP/ember-frames"
mkdir -p "$output"
export ANDROID_AVD_HOME="$RUNNER_TEMP/avd"
mkdir -p "$ANDROID_AVD_HOME"

image="system-images;android-34;google_apis;x86_64"
sdkmanager --install emulator "$image"
sudo chown "$(id -u):$(id -g)" /dev/kvm
echo no | avdmanager create avd --force -n frames -k "$image" --device pixel_6

emulator_pid=
stop_emulator() {
    if [[ -n $emulator_pid ]]; then
        timeout 20 adb emu kill >/dev/null 2>&1 || true
        kill "$emulator_pid" 2>/dev/null || true
        wait "$emulator_pid" 2>/dev/null || true
        emulator_pid=
    fi
}
trap stop_emulator EXIT
"$ANDROID_HOME/emulator/emulator" -avd frames -port "$port" -no-window -gpu swiftshader_indirect \
    -no-audio -no-boot-anim -no-snapshot -camera-front none -camera-back none >"$output/emulator.log" 2>&1 &
emulator_pid=$!
source head/.github/scripts/wait-for-boot.sh
wait_for_boot "$ANDROID_SERIAL" $((SECONDS + 600)) "$emulator_pid"
sleep 30

adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0

for revision in base head; do
    name=before
    if [[ $revision == head ]]; then name=after; fi
    adb install -g "$revision/app/build/outputs/apk/debug/app-debug.apk"
    adb install "$revision/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
    for theme in light dark; do
        night=no
        if [[ $theme == dark ]]; then night=yes; fi
        adb shell cmd uimode night "$night"
        sleep 5
        timeout 300 adb shell am instrument -w -e class dev.voltra.TmpEmberFramesTest -e theme "$theme" \
            dev.voltra.test/androidx.test.runner.AndroidJUnitRunner | tee "$output/$name-$theme.log"
        mkdir -p "$output/$name"
        adb exec-out run-as dev.voltra tar -C files/frames -cf - "$theme" | tar -xf - -C "$output/$name"
        grep -Fq 'OK (1 test)' "$output/$name-$theme.log"
    done
    adb uninstall dev.voltra.test
    adb uninstall dev.voltra
done
