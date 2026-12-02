#!/usr/bin/env bash
# Run only on a disposable hosted runner, after the debug and test APKs have been built.
set -euo pipefail

image="system-images;android-34;google_apis;x86_64"
sdkmanager --install emulator "$image"
test -c /dev/kvm
sudo chown "$(id -u):$(id -g)" /dev/kvm
echo no | avdmanager create avd -n voltra-ui-audit -k "$image" --device pixel_6

port=5556
device="emulator-$port"
export ANDROID_SERIAL="$device"
# Reserve this serial for the emulator owned by this job.
if adb devices | cut -f1 | grep -Fxq "$device"; then
    echo "The audit emulator serial is already in use" >&2
    exit 1
fi

emulator_log="$RUNNER_TEMP/voltra-emulator.log"
"$ANDROID_HOME/emulator/emulator" -avd voltra-ui-audit -port "$port" -no-window -gpu swiftshader_indirect \
    -no-audio -no-boot-anim -no-snapshot -camera-front none -camera-back none >"$emulator_log" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true; wait "$emulator_pid" 2>/dev/null || true' EXIT

timeout 90 adb wait-for-device
for attempt in {1..60}; do
    if [[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]]; then
        break
    fi
    if ! kill -0 "$emulator_pid" || [[ $attempt == 60 ]]; then
        tail -60 "$emulator_log"
        exit 1
    fi
    sleep 2
done

adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb shell settings put system accelerometer_rotation 0
adb shell wm user-rotation lock 0
adb shell wm density 160
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

output="$RUNNER_TEMP/voltra-ui-audit"
mkdir -p "$output"
for viewport in 360x800 540x900 720x960 800x360; do
    adb shell wm size "$viewport"
    for language in en ru; do
        adb shell cmd locale set-app-locales dev.voltra --user 0 --locales "$language"
        for theme in light dark; do
            night=no
            if [[ $theme == dark ]]; then night=yes; fi
            adb shell cmd uimode night "$night"
            for scale in 1.0 1.5 2.0; do
                adb shell settings put system font_scale "$scale"
                name="${viewport}-${language}-${theme}-${scale/./}"
                log="$output/$name.log"
                echo "::group::$name"
                timeout 65 adb shell am instrument -w -e class dev.voltra.UiAuditScreenshotTest#renderChangedScreens \
                    -e auditProfile "$name" -e auditLocale "$language" -e auditTheme "$theme" \
                    -e auditFont "$scale" -e auditWidth "${viewport%x*}" \
                    dev.voltra.test/androidx.test.runner.AndroidJUnitRunner | tee "$log"
                # am instrument can exit zero even on an assertion failure.
                adb exec-out run-as dev.voltra tar -C files -cf - "ui-audit/$name" | tar -xf - -C "$output"
                grep -Fq 'OK (1 test)' "$log"
                expected_frames=12
                if [[ $viewport == 360x800 ]]; then expected_frames=22; fi
                test "$(find "$output/ui-audit/$name" -name '*.png' | wc -l)" -eq "$expected_frames"
                echo "::endgroup::"
            done
        done
    done
done

# Changed paths on a 360 dp phone: retry, Back, scroll per tab, switch rows, buttons, headings, chart
# ticks, Health wording and live rotation, with matching and mismatched app and system themes.
adb shell wm size 360x800
for language in en ru; do
    adb shell cmd locale set-app-locales dev.voltra --user 0 --locales "$language"
    for combo in "light light 1.0" "dark dark 1.0" "light light 2.0" "dark dark 2.0" "dark light 2.0" "light dark 2.0"; do
        read -r app_theme system_theme scale <<<"$combo"
        night=no
        if [[ $system_theme == dark ]]; then night=yes; fi
        adb shell cmd uimode night "$night"
        adb shell settings put system font_scale "$scale"
        adb shell wm user-rotation lock 0
        name="paths-${language}-app-${app_theme}-system-${system_theme}-${scale/./}"
        log="$output/$name.log"
        echo "::group::$name"
        timeout 240 adb shell am instrument -w -e class dev.voltra.UiAuditScreenshotTest#exerciseChangedPaths \
            -e auditPaths 1 -e auditProfile "$name" -e auditLocale "$language" -e auditTheme "$app_theme" \
            -e auditSystem "$system_theme" -e auditFont "$scale" -e auditWidth 360 \
            dev.voltra.test/androidx.test.runner.AndroidJUnitRunner | tee "$log"
        adb exec-out run-as dev.voltra tar -C files -cf - "ui-audit/$name" | tar -xf - -C "$output"
        grep -Fq 'OK (1 test)' "$log"
        test "$(find "$output/ui-audit/$name" -name '*.png' | wc -l)" -eq 12
        echo "::endgroup::"
    done
done
