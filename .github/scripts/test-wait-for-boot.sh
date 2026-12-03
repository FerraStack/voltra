#!/usr/bin/env bash
# Out-of-process test of wait_for_boot with a fake adb. Every case runs in its own bash process, so the
# shell's SECONDS counter, its traps and its timeouts are the real ones. Needs only bash and coreutils.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
mkdir "$scratch/bin"

# The fake answers like a device in the state FAKE_ADB_STATE (default: a booted one), but only after
# FAKE_ADB_DELAY seconds. Its sleep does not hold the caller's pipe, so killing the fake ends the caller's
# wait like killing a real adb client.
printf '%s\n' \
    '#!/usr/bin/env bash' \
    'sleep "${FAKE_ADB_DELAY:-0}" >/dev/null 2>&1 </dev/null' \
    'case " $* " in' \
    '    *" get-state "*) echo "${FAKE_ADB_STATE:-device}" ;;' \
    '    *" getprop "*) printf "1\r\n" ;;' \
    'esac' >"$scratch/bin/adb"
chmod +x "$scratch/bin/adb"

failures=0
# run_case <name> <expected exit> <max seconds> <budget seconds> <adb delay> <pid kind> <adb state>
#
# Besides the exit status and the time, the case proves that no adb call was started with a limit below
# one second (`timeout 0` means no limit at all) or after the deadline. `timeout` is wrapped by a shell
# function, which runs in the process under test and records the SECONDS reading and the limit of every
# probe that wait_for_boot starts; the verdict is read from that record afterwards.
run_case() {
    local name=$1 expected=$2 max=$3 budget=$4 delay=$5 pid_kind=$6 state=${7:-device} tick=${8:-0}
    local started=$SECONDS status=0 output calls="$scratch/calls.$name"
    : >"$calls"
    output=$(
        PATH="$scratch/bin:$PATH" FAKE_ADB_DELAY=$delay FAKE_ADB_STATE=$state WAIT_LIB="$here/wait-for-boot.sh" \
            BUDGET=$budget PID_KIND=$pid_kind CALLS=$calls TICK_AT_KILL=$tick bash -c '
                set -euo pipefail
                source "$WAIT_LIB"
                timeout() {
                    echo "$SECONDS $1" >>"$CALLS"
                    command timeout "$@"
                }
                # The wait checks that the emulator is alive with `kill -0` before each probe. With
                # TICK_AT_KILL the clock reaches the deadline exactly there, which is the moment at which
                # the budget runs out between the loop check and the probe.
                kill() {
                    if [[ ${TICK_AT_KILL:-0} == 1 && ${1:-} == -0 ]]; then SECONDS=$deadline; fi
                    builtin kill "$@"
                }
                if [[ $PID_KIND == alive ]]; then
                    sleep 60 >/dev/null 2>&1 </dev/null &
                    pid=$!
                else
                    true &
                    pid=$!
                    wait "$pid"
                fi
                SECONDS=0
                deadline=$((SECONDS + BUDGET))
                status=0
                wait_for_boot emulator-5556 "$deadline" "$pid" || status=$?
                if [[ $PID_KIND == alive ]]; then kill "$pid" 2>/dev/null || true; fi
                # A probe that has no limit, or that started after the deadline second, is a failure of its own.
                while read -r at limit; do
                    if ((limit < 1)); then echo "a probe was started with a limit of $limit s" >&2; exit 90; fi
                    if ((at > deadline)); then echo "a probe was started at $at s, after the deadline at $deadline s" >&2; exit 91; fi
                done <"$CALLS"
                exit "$status"
            ' 2>&1
    ) || status=$?
    local elapsed=$((SECONDS - started)) probes
    probes=$(wc -l <"$calls")
    if ((status != expected || elapsed > max)); then
        echo "FAIL $name: exit $status (expected $expected) after ${elapsed}s (limit ${max}s), $probes probes: $output" >&2
        failures=$((failures + 1))
    else
        echo "ok   $name: exit $status after ${elapsed}s, $probes probes"
    fi
    LAST_PROBES=$probes
}

# expect_probes <name> <exact or maximum> <count>: a bound on what the last case started.
expect_probes() {
    local name=$1 kind=$2 count=$3
    if { [[ $kind == exactly ]] && ((LAST_PROBES != count)); } || { [[ $kind == at-most ]] && ((LAST_PROBES > count)); }; then
        echo "FAIL $name: $LAST_PROBES adb probes, expected $kind $count" >&2
        failures=$((failures + 1))
    fi
}

# A prompt answer inside the budget boots, with one state probe and one boot probe.
run_case "prompt reply" 0 8 6 0 alive
expect_probes "prompt reply" exactly 2
# Every reply takes longer than the whole budget: the wait must stop at the budget, not after the reply,
# and must not start a second probe once the budget is gone.
run_case "late reply is rejected at the budget" 1 4 2 4 alive
expect_probes "late reply is rejected at the budget" at-most 2
# The state reply fits in the budget, the boot reply arrives after it: still no success.
run_case "boot reply after the budget is rejected" 1 5 3 2 alive
expect_probes "boot reply after the budget is rejected" at-most 3
# A device that never reports a boot ends at the budget, and nothing is started after it.
run_case "never booted ends at the budget" 1 7 4 0 alive offline
expect_probes "never booted ends at the budget" at-most 4
# A dead emulator ends the wait at once, without a probe.
run_case "emulator exited" 1 3 30 0 dead
expect_probes "emulator exited" exactly 0
# A budget that is already spent, or negative, starts no adb call at all, so no probe can run unbounded.
run_case "spent budget starts no adb call" 1 3 0 0 alive
expect_probes "spent budget starts no adb call" exactly 0
run_case "negative budget starts no adb call" 1 3 -5 0 alive
expect_probes "negative budget starts no adb call" exactly 0
run_case "spent budget with a slow adb starts no adb call" 1 3 0 30 alive
expect_probes "spent budget with a slow adb starts no adb call" exactly 0
# The budget runs out after the loop check and before the probe: the clock is moved to the deadline at the
# liveness check. The old wait computed zero seconds left there and ran `timeout 0 adb`, which has no limit.
run_case "budget spent between the loop check and the probe" 1 3 5 30 alive device 1
expect_probes "budget spent between the loop check and the probe" exactly 0

# The probe budget itself, at its boundary. Zero or less is refused and prints nothing: this is what keeps
# `timeout 0` (no limit) away from adb.
budget_case() {
    local name=$1 expected_status=$2 expected_output=$3 deadline_offset=$4
    local out status=0
    out=$(WAIT_LIB="$here/wait-for-boot.sh" OFFSET=$deadline_offset bash -c '
        set -euo pipefail
        source "$WAIT_LIB"
        SECONDS=100
        boot_probe_budget "$((SECONDS + OFFSET))"
    ') || status=$?
    if ((status != expected_status)) || [[ $out != "$expected_output" ]]; then
        echo "FAIL $name: status $status output '$out' (expected $expected_status '$expected_output')" >&2
        failures=$((failures + 1))
    else
        echo "ok   $name: status $status output '$out'"
    fi
}
budget_case "budget of zero is refused" 1 "" 0
budget_case "budget of minus one is refused" 1 "" -1
budget_case "budget far in the past is refused" 1 "" -3600
budget_case "long budget is capped at ten seconds" 0 10 600

if ((failures > 0)); then
    echo "$failures case(s) failed" >&2
    exit 1
fi
echo "all wait_for_boot cases passed"
