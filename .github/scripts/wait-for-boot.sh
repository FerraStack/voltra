#!/usr/bin/env bash
# Sourced by render-ui-audit.sh and by test-wait-for-boot.sh.
#
# wait_for_boot <device> <deadline> <emulator pid>
#
# <deadline> is a value of the shell's SECONDS counter. The wait is enforced across the adb calls, not
# only between them: every probe is capped by the time that is left, and a boot that is reported after
# the deadline is rejected, so a slow adb answer can never turn into a success past the budget.
# Returns 0 only when the system reported it had booted before the deadline.

# boot_probe_budget <deadline>
#
# Prints the number of whole seconds (1 to 10) that one adb probe may take, and returns 0; or prints
# nothing and returns 1 when no time is left. `timeout 0` means "no limit", so a budget of zero or less
# must never reach `timeout`: the caller starts no adb call when this returns 1. The time left is read
# once, here, so a second that ticks between a check and a use cannot turn a positive budget into zero.
boot_probe_budget() {
    local left=$(($1 - SECONDS))
    if ((left <= 0)); then
        return 1
    fi
    echo $((left < 10 ? left : 10))
}

wait_for_boot() {
    local device=$1 deadline=$2 pid=$3
    local probe state booted
    while :; do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "The emulator process exited before the system booted" >&2
            return 1
        fi
        # Read the time left as late as possible before the call it limits.
        if ! probe=$(boot_probe_budget "$deadline"); then
            break
        fi
        state=$(timeout "$probe" adb -s "$device" get-state 2>/dev/null || true)
        if [[ $state == device ]] && probe=$(boot_probe_budget "$deadline"); then
            booted=$(timeout "$probe" adb -s "$device" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
            # A reply that arrived after the deadline does not count.
            if [[ $booted == 1 ]] && ((SECONDS < deadline)); then
                return 0
            fi
        fi
        if probe=$(boot_probe_budget "$deadline"); then
            sleep $((probe < 3 ? probe : 3))
        fi
    done
    echo "The emulator did not finish booting within its budget" >&2
    return 1
}
