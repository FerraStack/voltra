#!/usr/bin/env bash
# Sourced by render-ui-audit.sh and by test-wait-for-boot.sh.
#
# wait_for_boot <device> <deadline> <emulator pid>
#
# <deadline> is a value of the shell's SECONDS counter. The wait is enforced across the adb calls, not
# only between them: every probe is capped by the time that is left, and a boot that is reported after
# the deadline is rejected, so a slow adb answer can never turn into a success past the budget.
# Returns 0 only when the system reported it had booted before the deadline.
wait_for_boot() {
    local device=$1 deadline=$2 pid=$3
    local left probe state booted
    while ((SECONDS < deadline)); do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "The emulator process exited before the system booted" >&2
            return 1
        fi
        left=$((deadline - SECONDS))
        probe=$((left < 10 ? left : 10))
        state=$(timeout "$probe" adb -s "$device" get-state 2>/dev/null || true)
        left=$((deadline - SECONDS))
        if [[ $state == device ]] && ((left > 0)); then
            probe=$((left < 10 ? left : 10))
            booted=$(timeout "$probe" adb -s "$device" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
            # A reply that arrived after the deadline does not count.
            if [[ $booted == 1 ]] && ((SECONDS < deadline)); then
                return 0
            fi
        fi
        left=$((deadline - SECONDS))
        if ((left > 0)); then
            sleep $((left < 3 ? left : 3))
        fi
    done
    echo "The emulator did not finish booting within its budget" >&2
    return 1
}
