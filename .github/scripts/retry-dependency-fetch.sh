#!/usr/bin/env bash
# Runs a build command and tries it again only when it failed because a plugin or library could not be fetched.
# Maven Central and the plugin portal fail transiently on hosted runners; a compile error, or any other failure, is
# the same on every attempt and ends at once with the command's own status.
#
# Usage: retry-dependency-fetch.sh <command> [argument...]
# FETCH_RETRY_DELAY: seconds between attempts (default 30).
set -uo pipefail

attempts=3
delay=${FETCH_RETRY_DELAY:-30}
log=$(mktemp)
trap 'rm -f "$log"' EXIT

# True when the log of a failed run says that something could not be fetched.
fetch_failed() {
    # A compiler or resource error is deterministic, whatever else the log says.
    if grep -Eq '^e: |Compilation (error|failed)|: error: |AAPT: error' "$1"; then
        return 1
    fi
    grep -Eq 'Could not (resolve|download|GET|HEAD) |was not found in any of the following sources|status code:? (429|5[0-9][0-9])|Connection (reset|refused|timed out)|(Read|connect|Connect) timed out|SocketTimeoutException|UnknownHostException|SSLHandshakeException|Remote host terminated the handshake' "$1"
}

status=1
for ((attempt = 1; attempt <= attempts; attempt++)); do
    echo "::group::attempt $attempt"
    "$@" 2>&1 | tee "$log"
    status=${PIPESTATUS[0]}
    echo "::endgroup::"
    if ((status == 0)); then
        exit 0
    fi
    if ! fetch_failed "$log"; then
        echo "::error::Attempt $attempt failed (status $status) for a reason a retry cannot change"
        exit "$status"
    fi
    echo "::warning::Attempt $attempt could not fetch a dependency"
    if ((attempt < attempts)); then
        sleep "$delay"
    fi
done
exit "$status"
