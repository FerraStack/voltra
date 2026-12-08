#!/usr/bin/env bash
# Tests retry-dependency-fetch.sh with a stand-in command that counts its runs.
set -euo pipefail

script="$(dirname "${BASH_SOURCE[0]}")/retry-dependency-fetch.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export FETCH_RETRY_DELAY=0

# The stand-in: run N prints $work/out.N (or the last such file) and exits with $work/status.N (or the last one).
cat >"$work/build" <<'STUB'
#!/usr/bin/env bash
dir=$(dirname "$0")
run=$(($(cat "$dir/runs" 2>/dev/null || echo 0) + 1))
echo "$run" >"$dir/runs"
n=$run
while [[ ! -f $dir/out.$n ]]; do n=$((n - 1)); done
cat "$dir/out.$n"
exit "$(cat "$dir/status.$n")"
STUB
chmod +x "$work/build"

failures=0

# case_ <name> <expected runs> <expected status> <status> <output> [<status> <output>...]
case_() {
    local name=$1 runs=$2 expected=$3
    shift 3
    rm -f "$work"/out.* "$work"/status.* "$work/runs"
    local n=0
    while (($#)); do
        n=$((n + 1))
        echo "$1" >"$work/status.$n"
        printf '%s\n' "$2" >"$work/out.$n"
        shift 2
    done
    local status=0
    bash "$script" "$work/build" >"$work/log" 2>&1 || status=$?
    local ran
    ran=$(cat "$work/runs")
    if [[ $ran == "$runs" && $status == "$expected" ]]; then
        echo "ok: $name"
    else
        echo "FAILED: $name: ran $ran times (expected $runs), status $status (expected $expected)"
        failures=$((failures + 1))
    fi
}

compile="e: file:///src/App.kt:3:5 Unresolved reference 'nothing'.
> Task :app:compileDebugKotlin FAILED
> Compilation error. See log for more details"
limited="> Could not resolve all files for configuration ':app:debugCompileClasspath'.
   > Could not GET 'https://repo.example/a.pom'. Received status code 429 from server: Too Many Requests"
plugin="Plugin [id: 'com.android.application', version: '9.1.1'] was not found in any of the following sources:"

case_ "success runs once" 1 0 0 "BUILD SUCCESSFUL"
case_ "a Kotlin compile error runs once" 1 1 1 "$compile"
case_ "a Java compile error runs once" 1 1 1 "App.java:3: error: cannot find symbol"
case_ "a resource error runs once" 1 1 1 "app:processDebugResources: AAPT: error: resource not found."
case_ "a compile error after a fetch warning runs once" 1 1 1 "$limited
$compile"
case_ "an unknown failure runs once and keeps its status" 1 7 7 "> Something else went wrong"
case_ "a fetch failure is tried three times" 3 1 1 "$limited"
case_ "a missing plugin is tried three times" 3 1 1 "$plugin"
case_ "a fetch that recovers succeeds" 2 0 1 "$limited" 0 "BUILD SUCCESSFUL"
case_ "a compile error after a recovered fetch is not tried again" 2 1 1 "$limited" 1 "$compile"

((failures == 0))
