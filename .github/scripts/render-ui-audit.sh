#!/usr/bin/env bash
# Run only on a disposable hosted runner, after the debug and test APKs have been built.
set -euo pipefail

port=5556
device="emulator-$port"
export ANDROID_SERIAL="$device"
avd_name=voltra-ui-audit

# Everything below this directory is uploaded by the workflow even when this script fails, so it
# exists before any setup step that can fail, and the exit handler below is installed with it.
output="$RUNNER_TEMP/voltra-ui-audit"
mkdir -p "$output"
emulator_log="$output/emulator.log"
: >"$emulator_log"

emulator_pid=
# shellcheck source=stop-child.sh
source "$(dirname "${BASH_SOURCE[0]}")/stop-child.sh"
stop_emulator() {
    if [[ -n $emulator_pid ]]; then
        timeout 20 adb -s "$device" emu kill >/dev/null 2>&1 || true
        # The recorded PID gets TERM, then KILL, and every wait is bounded (stop-child.sh, tested by
        # test-stop-child.sh). A stuck emulator gets an error annotation and the cleanup stops waiting at its bound;
        # the exit status of this script is not changed by the cleanup, so the audit steps decide the job's result.
        stop_child "$emulator_pid" 60 10 || echo "::error::the emulator process $emulator_pid could not be stopped" >&2
        emulator_pid=
    fi
}
on_exit() {
    local status=$?
    if ((status != 0)); then
        echo "::group::emulator log (last 80 lines)"
        tail -80 "$emulator_log" || true
        echo "::endgroup::"
        timeout 30 adb -s "$device" logcat -d -t 3000 >"$output/logcat.txt" 2>&1 || true
        {
            echo "AVD home: ${ANDROID_AVD_HOME:-unset}"
            ls -la "${ANDROID_AVD_HOME:-/nonexistent}" 2>&1 || true
        } >"$output/avd.txt"
    fi
    stop_emulator
}
trap on_exit EXIT

# One AVD directory, named here and read by both the tool that creates the AVD and the emulator that
# starts it. Without this the two can resolve different user directories and the emulator then reports
# an unknown AVD name.
avd_home="$RUNNER_TEMP/avd"
mkdir -p "$avd_home"
export ANDROID_AVD_HOME="$avd_home"

image="system-images;android-34;google_apis;x86_64"
sdkmanager --install emulator "$image"
test -c /dev/kvm
sudo chown "$(id -u):$(id -g)" /dev/kvm
echo no | avdmanager create avd --force -n "$avd_name" -k "$image" --device pixel_6

# Prove the AVD is where the emulator will look before spending a boot budget on it.
test -f "$avd_home/$avd_name.ini" || { echo "avdmanager did not write $avd_name.ini into the pinned directory" >&2; exit 1; }
test -d "$avd_home/$avd_name.avd" || { echo "avdmanager did not create $avd_name.avd in the pinned directory" >&2; exit 1; }
"$ANDROID_HOME/emulator/emulator" -list-avds | tee -a "$emulator_log" | grep -Fxq "$avd_name" ||
    { echo "The emulator does not list $avd_name" >&2; exit 1; }

# The Gradle daemon of the build step is no longer needed and holds memory the emulator wants.
./gradlew --stop >/dev/null 2>&1 || true

adb start-server
# Reserve this serial for the emulator owned by this job.
if adb devices | cut -f1 | grep -Fxq "$device"; then
    echo "The audit emulator serial is already in use" >&2
    exit 1
fi

start_emulator() {
    echo "--- emulator start, attempt $1 ($(date -u +%H:%M:%S))" >>"$emulator_log"
    "$ANDROID_HOME/emulator/emulator" -avd "$avd_name" -port "$port" -no-window -gpu swiftshader_indirect \
        -no-audio -no-boot-anim -no-snapshot -camera-front none -camera-back none >>"$emulator_log" 2>&1 &
    emulator_pid=$!
}

# A cold boot without a snapshot can take several minutes on a hosted runner. One deadline covers
# every attempt, so a stalled emulator costs at most this budget, not one budget per attempt. The wait
# itself, which caps every adb call by the time left, is tested by test-wait-for-boot.sh.
# shellcheck source=wait-for-boot.sh
source "$(dirname "${BASH_SOURCE[0]}")/wait-for-boot.sh"
boot_deadline=$((SECONDS + 600))

booted=
for attempt in 1 2 3; do
    start_emulator "$attempt"
    if wait_for_boot "$device" "$boot_deadline" "$emulator_pid"; then
        booted=yes
        break
    fi
    stop_emulator
    if ((SECONDS >= boot_deadline)); then break; fi
    timeout 20 adb kill-server || true
    timeout 20 adb start-server || true
done
if [[ -z $booted ]]; then
    echo "The emulator did not boot within the 600 second budget" >&2
    exit 1
fi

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
# Lets the app bind its own widget to a host in the widget host check below. API 34 answers "No shell
# command implementation." to `cmd appwidget`; the grant is the `appwidget` utility. A refusal stops the
# job here, and the widget host test itself asserts that the bind then succeeds.
grant_log="$output/grantbind.log"
adb shell appwidget grantbind --package dev.voltra.debug --user 0 2>&1 | tee "$grant_log"
if grep -Eiq 'no shell command|not found|exception|usage' "$grant_log"; then
    echo "The widget bind grant was refused" >&2
    exit 1
fi

# The screen behind the import summary takes neither the system's touches nor its keys. A 360x800 phone in English.
adb shell wm size 360x800
adb shell cmd locale set-app-locales dev.voltra.debug --user 0 --locales en
adb shell cmd uimode night no
adb shell settings put system font_scale 1.0
log="$output/modality.log"
echo "::group::modality"
timeout 240 adb shell am instrument -w -e class dev.voltra.ImportDialogModalityTest -e modality 1 \
    dev.voltra.debug.test/androidx.test.runner.AndroidJUnitRunner | tee "$log"
adb exec-out run-as dev.voltra.debug tar -C files -cf - ui-audit/modality | tar -xf - -C "$output"
grep -Fq 'OK (2 tests)' "$log"
test "$(find "$output/ui-audit/modality" -name '*.png' | wc -l)" -eq 4
echo "::endgroup::"

# The four named viewports and two intermediate widths: 600 dp is where the navigation rail starts, 840 dp is where
# the content column reaches its cap and the Overview metrics go to four columns. A manual run may name fewer in
# AUDIT_VIEWPORTS to look at one of them (check-viewports.sh accepts the same list).
viewports=${AUDIT_VIEWPORTS:-360x800 540x900 600x900 720x960 800x360 840x960}
if [[ $viewports == none ]]; then viewports=; fi
for viewport in $viewports; do
    adb shell wm size "$viewport"
    for language in en ru; do
        adb shell cmd locale set-app-locales dev.voltra.debug --user 0 --locales "$language"
        for theme in light dark; do
            night=no
            if [[ $theme == dark ]]; then night=yes; fi
            adb shell cmd uimode night "$night"
            for scale in 1.0 1.5 2.0; do
                adb shell settings put system font_scale "$scale"
                name="${viewport}-${language}-${theme}-${scale/./}"
                log="$output/$name.log"
                echo "::group::$name"
                timeout 300 adb shell am instrument -w -e class dev.voltra.UiAuditScreenshotTest#renderChangedScreens \
                    -e auditProfile "$name" -e auditLocale "$language" -e auditTheme "$theme" \
                    -e auditFont "$scale" -e auditWidth "${viewport%x*}" \
                    dev.voltra.debug.test/androidx.test.runner.AndroidJUnitRunner | tee "$log"
                # am instrument can exit zero even on an assertion failure.
                adb exec-out run-as dev.voltra.debug tar -C files -cf - "ui-audit/$name" | tar -xf - -C "$output"
                grep -Fq 'OK (1 test)' "$log"
                expected_frames=12
                if [[ $viewport == 360x800 ]]; then expected_frames=22; fi
                test "$(find "$output/ui-audit/$name" -name '*.png' | wc -l)" -eq "$expected_frames"
                echo "::endgroup::"
            done
        done
    done
done

# The first read fails in the view model's constructor: held back like every other read, no failure may
# show, so the failure that the next check sees is the constructor's own.
adb shell wm size 360x800
adb shell cmd locale set-app-locales dev.voltra.debug --user 0 --locales en
adb shell cmd uimode night no
adb shell settings put system font_scale 1.0
log="$output/startup-control.log"
echo "::group::startup-control"
timeout 120 adb shell am instrument -w -e class dev.voltra.UiAuditScreenshotTest#startupFailureNeedsTheConstructorRead \
    -e auditStartupControl 1 dev.voltra.debug.test/androidx.test.runner.AndroidJUnitRunner | tee "$log"
grep -Fq 'OK (1 test)' "$log"
echo "::endgroup::"

# Changed paths on a 360 dp phone: retry, Back, scroll per tab, switch rows, buttons, headings, chart
# ticks, Health wording and rotation of an open activity, with matching and mismatched app and system themes.
adb shell wm size 360x800
for language in en ru; do
    adb shell cmd locale set-app-locales dev.voltra.debug --user 0 --locales "$language"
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
        timeout 300 adb shell am instrument -w -e class dev.voltra.UiAuditScreenshotTest#exerciseChangedPaths \
            -e auditPaths 1 -e auditProfile "$name" -e auditLocale "$language" -e auditTheme "$app_theme" \
            -e auditSystem "$system_theme" -e auditFont "$scale" -e auditWidth 360 \
            dev.voltra.debug.test/androidx.test.runner.AndroidJUnitRunner | tee "$log"
        adb exec-out run-as dev.voltra.debug tar -C files -cf - "ui-audit/$name" | tar -xf - -C "$output"
        grep -Fq 'OK (1 test)' "$log"
        test "$(find "$output/ui-audit/$name" -name '*.png' | wc -l)" -eq 18
        echo "::endgroup::"
    done
done

# A widget bound to a real host view: one instance with a 180x110 dp and a 260x80 dp configuration, resized
# and rotated, in both themes and languages at normal and large font.
for language in en ru; do
    adb shell cmd locale set-app-locales dev.voltra.debug --user 0 --locales "$language"
    for theme in light dark; do
        night=no
        if [[ $theme == dark ]]; then night=yes; fi
        adb shell cmd uimode night "$night"
        for scale in 1.0 2.0; do
            adb shell settings put system font_scale "$scale"
            adb shell wm user-rotation lock 0
            name="host-${language}-${theme}-${scale/./}"
            log="$output/$name.log"
            echo "::group::$name"
            timeout 240 adb shell am instrument -w -e class dev.voltra.UiAuditScreenshotTest#exerciseHostedWidget \
                -e auditHostedWidget 1 -e auditProfile "$name" -e auditLocale "$language" -e auditTheme "$theme" \
                -e auditFont "$scale" -e auditWidth 360 \
                dev.voltra.debug.test/androidx.test.runner.AndroidJUnitRunner | tee "$log"
            adb exec-out run-as dev.voltra.debug tar -C files -cf - "ui-audit/$name" | tar -xf - -C "$output"
            grep -Fq 'OK (1 test)' "$log"
            test "$(find "$output/ui-audit/$name" -name '*.png' | wc -l)" -eq 6
            echo "::endgroup::"
        done
    done
done
