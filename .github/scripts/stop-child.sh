#!/usr/bin/env bash
# Stops one child process that this script started, by the PID it recorded, within a bounded time. Sourced by
# render-ui-audit.sh and tested without an emulator by test-stop-child.sh.
#
# stop_child PID [GRACE_SECONDS] [KILL_SECONDS]
#   Sends TERM and waits up to GRACE_SECONDS for the process to exit. If it is still there, sends KILL and waits up
#   to KILL_SECONDS more. Returns 0 once the process has exited and been reaped, 1 when it is still alive after KILL.
#   `wait` is only called once the process is gone, so a stuck process can never block the caller.
#
# A zombie has exited: it is gone for this purpose, and `wait` reaps it at once. Linux /proc says whether a process
# is a zombie; where /proc is missing, `kill -0` is the fallback (it also succeeds on a zombie, so that path can only
# wait longer, never stop early).

# Whether PID is a process that has not exited yet.
child_alive() {
    local stat
    if [[ -r /proc/$1/stat ]]; then
        # cat, not a redirect: a process reaped between the test above and this read must not print an error.
        stat=$(cat "/proc/$1/stat" 2>/dev/null) || return 1
        # The state is the field after the command name, which is in parentheses and may hold spaces.
        case ${stat##*) } in
            Z* | X*) return 1 ;;
            *) return 0 ;;
        esac
    fi
    kill -0 "$1" 2>/dev/null
}

# Polls PID for up to SECONDS (tenths of a second are counted) until it is gone. Returns 1 when it is still there.
wait_until_gone() {
    local tenths=$((${2:-10} * 10)) i
    for ((i = 0; i <= tenths; i++)); do
        child_alive "$1" || return 0
        if ((i < tenths)); then sleep 0.1; fi
    done
    return 1
}

stop_child() {
    local pid=$1 grace=${2:-30} kill_wait=${3:-10}
    if ! child_alive "$pid"; then
        wait "$pid" 2>/dev/null || true
        return 0
    fi
    kill -TERM "$pid" 2>/dev/null || true
    if ! wait_until_gone "$pid" "$grace"; then
        echo "::warning::process $pid did not stop $grace s after TERM; sending KILL" >&2
        kill -KILL "$pid" 2>/dev/null || true
        if ! wait_until_gone "$pid" "$kill_wait"; then
            echo "process $pid is still running $kill_wait s after KILL" >&2
            return 1
        fi
    fi
    wait "$pid" 2>/dev/null || true
    return 0
}
