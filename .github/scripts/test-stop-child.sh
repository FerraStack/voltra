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

# 1. A slow child that ignores TERM. `exec` keeps the same PID, and an ignored signal stays ignored across exec, so
#    only KILL can stop it. The stop must escalate, warn, and return well inside grace + kill budget.
bash -c 'trap "" TERM; exec sleep 600' >/dev/null 2>&1 &
slow=$!
# Wait until the child really ignores TERM (bit 15 of its SigIgn mask), or a TERM sent too early kills it and the
# escalation below is never tested. The loop is bounded; if the bit never shows, the checks below fail.
for _ in $(seq 50); do
    sigign=$(awk '/^SigIgn:/ {print $2}' "/proc/$slow/status" 2>/dev/null || true)
    if [[ -n $sigign ]] && (((16#$sigign >> 14) & 1)); then break; fi
    sleep 0.1
done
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

# 3. A child that has already exited but is not reaped yet (a zombie). It counts as gone, and `wait` reaps it.
sh -c 'exit 0' &
zombie=$!
sleep 0.5
if ! child_alive "$zombie"; then :; else fail "an exited child that is not reaped is reported alive"; fi
started=$SECONDS
stop_child "$zombie" 5 5 2>"$scratch/zombie.err" || fail "an exited child was not reported stopped"
if ((SECONDS - started > 2)); then fail "a zombie took too long to stop"; fi

# 4. A PID that does not exist is gone at once and returns 0, with no `wait` error.
stop_child 999999 1 1 2>"$scratch/none.err" || fail "a missing PID was not reported stopped"

# 5. The failure path: a process that is still alive after KILL makes the stop return 1 and say so, within the
#    budget. No real process survives KILL here, so the liveness check is replaced for this case only; the original
#    is kept under another name and put back afterwards.
eval "$(declare -f child_alive | sed '1s/^child_alive /child_alive_original /')"
child_alive() { return 0; }
started=$SECONDS
if stop_child 999998 1 1 2>"$scratch/stuck.err"; then
    fail "a process that survives KILL was reported stopped"
fi
eval "$(declare -f child_alive_original | sed '1s/^child_alive_original /child_alive /')"
elapsed=$((SECONDS - started))
if ((elapsed > 4)); then fail "the stop of a process that survives KILL took $elapsed s; the bound is 1 s + 1 s"; fi
if ! grep -q 'still running' "$scratch/stuck.err"; then fail "a process that survives KILL was not reported: $(cat "$scratch/stuck.err")"; fi

if ((failures > 0)); then
    echo "$failures check(s) failed"
    exit 1
fi
echo "stop-child: all checks passed"
