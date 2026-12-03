#!/usr/bin/env bash
# Out-of-process test of wait_for_boot with a fake adb. Every case runs in its own bash process, so the
# shell's SECONDS counter, its traps and its timeouts are the real ones. Needs only bash and coreutils.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
mkdir "$scratch/bin"

# The fake answers like a booted device, but only after FAKE_ADB_DELAY seconds. Its sleep does not
# hold the caller's pipe, so killing the fake ends the caller's wait like killing a real adb client.
printf '%s\n' \
    '#!/usr/bin/env bash' \
    'sleep "${FAKE_ADB_DELAY:-0}" >/dev/null 2>&1 </dev/null' \
    'case " $* " in' \
    '    *" get-state "*) echo device ;;' \
    '    *" getprop "*) printf "1\r\n" ;;' \
    'esac' >"$scratch/bin/adb"
chmod +x "$scratch/bin/adb"

failures=0
# run_case <name> <expected exit> <max seconds> <budget seconds> <adb delay> <pid kind>
run_case() {
    local name=$1 expected=$2 max=$3 budget=$4 delay=$5 pid_kind=$6
    local started=$SECONDS status=0 output
    output=$(
        PATH="$scratch/bin:$PATH" FAKE_ADB_DELAY=$delay WAIT_LIB="$here/wait-for-boot.sh" \
            BUDGET=$budget PID_KIND=$pid_kind bash -c '
                set -euo pipefail
                source "$WAIT_LIB"
                if [[ $PID_KIND == alive ]]; then
                    sleep 60 >/dev/null 2>&1 </dev/null &
                    pid=$!
                else
                    true &
                    pid=$!
                    wait "$pid"
                fi
                SECONDS=0
                status=0
                wait_for_boot emulator-5556 "$((SECONDS + BUDGET))" "$pid" || status=$?
                if [[ $PID_KIND == alive ]]; then kill "$pid" 2>/dev/null || true; fi
                exit "$status"
            ' 2>&1
    ) || status=$?
    local elapsed=$((SECONDS - started))
    if ((status != expected || elapsed > max)); then
        echo "FAIL $name: exit $status (expected $expected) after ${elapsed}s (limit ${max}s): $output" >&2
        failures=$((failures + 1))
    else
        echo "ok   $name: exit $status after ${elapsed}s"
    fi
}

# A prompt answer inside the budget boots.
run_case "prompt reply" 0 8 6 0 alive
# Every reply takes longer than the whole budget: the wait must stop at the budget, not after the reply.
run_case "late reply is rejected at the budget" 1 4 2 4 alive
# The state reply fits in the budget, the boot reply arrives after it: still no success.
run_case "boot reply after the budget is rejected" 1 5 3 2 alive
# A dead emulator ends the wait at once.
run_case "emulator exited" 1 3 30 0 dead

if ((failures > 0)); then
    echo "$failures case(s) failed" >&2
    exit 1
fi
echo "all wait_for_boot cases passed"
