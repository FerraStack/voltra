#!/usr/bin/env bash
# Tests stop-child.sh with slow children and no emulator. The children are real processes this script started, so
# `wait` and the process states are the real ones. Every case runs in this shell so that the children are its own jobs.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
# shellcheck source=stop-child.sh
source "$here/stop-child.sh"

failures=0
fail() {
    echo "FAIL: $1"
    failures=$((failures + 1))
}

# Waits, up to 5 s, until the process ignores TERM (bit 15 of its SigIgn mask). Returns 1 if the bit never shows.
wait_until_ignores_term() {
    local sigign i
    for ((i = 0; i < 50; i++)); do
        sigign=$(awk '/^SigIgn:/ {print $2}' "/proc/$1/status" 2>/dev/null || true)
        if [[ -n $sigign ]] && (((16#$sigign >> 14) & 1)); then return 0; fi
        sleep 0.1
    done
    return 1
}

# Prints the state letter of PID from /proc (R, S, Z, ...), or "gone" when there is no such process.
state_of() {
    local stat
    stat=$(cat "/proc/$1/stat" 2>/dev/null) || { echo gone; return 0; }
    stat=${stat##*) }
    echo "${stat%% *}"
}

# 1. A slow child that ignores TERM. `exec` keeps the same PID, and an ignored signal stays ignored across exec, so
#    only KILL can stop it. The stop must escalate, warn, and return well inside grace + kill budget.
bash -c 'trap "" TERM; exec sleep 600' >/dev/null 2>&1 &
slow=$!
# Wait until the child really ignores TERM, or a TERM sent too early kills it and the escalation is never tested.
wait_until_ignores_term "$slow" || fail "the slow child never ignored TERM, so the escalation is not tested"
started=$SECONDS
if stop_child "$slow" 1 5 2>"$scratch/slow.err"; then :; else fail "a child that ignores TERM was not stopped by KILL: $(cat "$scratch/slow.err")"; fi
elapsed=$((SECONDS - started))
if ((elapsed > 4)); then fail "the stop of a child that ignores TERM took $elapsed s; the bound is 1 s grace plus KILL"; fi
if ! grep -q 'sending KILL' "$scratch/slow.err"; then fail "no escalation warning for a child that ignores TERM"; fi
if child_alive "$slow"; then fail "the child that ignores TERM is still alive after the stop"; fi

# 2. A child that exits on TERM at once: no escalation, no warning, and the stop returns at once.
sleep 600 >/dev/null 2>&1 &
prompt=$!
started=$SECONDS
stop_child "$prompt" 5 5 2>"$scratch/prompt.err" || fail "a child that exits on TERM was not reported stopped"
elapsed=$((SECONDS - started))
if ((elapsed > 2)); then fail "a child that exits on TERM took $elapsed s to stop"; fi
if [[ -s $scratch/prompt.err ]]; then fail "a child that exits on TERM printed: $(cat "$scratch/prompt.err")"; fi

# 3. A child that has exited but is not reaped (a zombie). It counts as gone. Bash reaps its own background jobs as
#    soon as they exit, so the zombie is made by a shell this script does not wait for: the middle shell starts an
#    exiting child, prints both PIDs, and becomes `sleep` (same PID), which never reaps it. The poll ends as soon as
#    the child is Z; its bound is 5 s.
read -r parent zombie < <(sh -c 'sh -c "exit 0" & echo "$$ $!"; exec sleep 600')
for ((i = 0; i < 50; i++)); do
    [[ $(state_of "$zombie") == Z ]] && break
    sleep 0.1
done
if [[ $(state_of "$zombie") != Z ]]; then fail "the exited child did not become a zombie within 5 s"; fi
if ! child_alive "$zombie"; then :; else fail "an exited child that is not reaped is reported alive"; fi
started=$SECONDS
stop_child "$zombie" 5 5 2>"$scratch/zombie.err" || fail "an exited child was not reported stopped"
if ((SECONDS - started > 2)); then fail "a zombie took too long to stop"; fi
if [[ -s $scratch/zombie.err ]]; then fail "a zombie printed: $(cat "$scratch/zombie.err")"; fi
kill "$parent" 2>/dev/null || true

# 4. A PID that does not exist is gone at once and returns 0. The PID is one this script started and reaped, so it
#    cannot be another process's PID.
sh -c 'exit 0' &
reaped=$!
wait "$reaped"
stop_child "$reaped" 1 1 2>"$scratch/none.err" || fail "a reaped PID was not reported stopped"
if [[ -s $scratch/none.err ]]; then fail "a reaped PID printed: $(cat "$scratch/none.err")"; fi

# 5. The failure path. No process can survive KILL, so this case stubs KILL for one child this script started: that
#    child ignores TERM, the stubbed KILL is counted and never sent, and the stop must return 1 and say so within the
#    budget. The stub only matches -KILL; every other signal is the builtin. The child is killed for real afterwards.
bash -c 'trap "" TERM; exec sleep 600' >/dev/null 2>&1 &
stubborn=$!
kill_sent=0
if wait_until_ignores_term "$stubborn"; then
    kill() {
        if [[ ${1:-} == -KILL ]]; then
            kill_sent=$((kill_sent + 1))
            return 0
        fi
        builtin kill "$@"
    }
    started=$SECONDS
    if stop_child "$stubborn" 1 1 2>"$scratch/stuck.err"; then
        fail "a process that survives KILL was reported stopped"
    fi
    unset -f kill
    elapsed=$((SECONDS - started))
    if ((kill_sent != 1)); then fail "KILL was attempted $kill_sent times for a process that ignores TERM, expected once"; fi
    if ((elapsed > 4)); then fail "the stop of a process that survives KILL took $elapsed s; the bound is 1 s + 1 s"; fi
    if ! grep -q 'still running' "$scratch/stuck.err"; then fail "a process that survives KILL was not reported: $(cat "$scratch/stuck.err")"; fi
else
    fail "the stubborn child never ignored TERM, so the failure path is not tested"
fi
builtin kill -KILL "$stubborn" 2>/dev/null || true
wait "$stubborn" 2>/dev/null || true

if ((failures > 0)); then
    echo "$failures check(s) failed"
    exit 1
fi
echo "stop-child: all checks passed"
