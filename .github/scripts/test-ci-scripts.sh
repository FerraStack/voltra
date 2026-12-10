#!/usr/bin/env bash
# Runs check-viewports.sh and prefetch-robolectric.sh out of process. curl and javap are replaced by fakes, so nothing
# is downloaded.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failures=0
fail() {
    echo "FAIL: $1"
    failures=$((failures + 1))
}

for value in '' none 360x800 '800x360 360x800' '360x800 540x900 720x960 800x360' '360x800 540x900 600x900 720x960 800x360 840x960' '840x960' ' 720x960 '; do
    bash "$here/check-viewports.sh" "$value" >/dev/null || fail "viewports '$value' was rejected"
done
for value in ' ' bogus 360x801 360x800x 'none 360x800' ' none' '*' '360x800,540x900' '360x800;id' $'360x800\nnone'; do
    if out=$(bash "$here/check-viewports.sh" "$value"); then
        fail "viewports $(printf '%q' "$value") was accepted"
    elif [[ $out != '::error '* || $(wc -l <<<"$out") -ne 1 ]]; then
        fail "viewports $(printf '%q' "$value") gave no one-line error: $out"
    fi
done

mkdir -p "$work/bin"
# The fake curl writes the URL into the output file, or fails for a URL that matches $FAKE_CURL_FAIL.
cat >"$work/bin/curl" <<'FAKE'
#!/usr/bin/env bash
out= url=
while (($#)); do
    case $1 in
        --output) out=$2; shift ;;
        https://*) url=$1 ;;
    esac
    shift
done
if [[ -n ${FAKE_CURL_FAIL:-} && $url == *$FAKE_CURL_FAIL* ]]; then
    echo partial >"$out"
    exit 22
fi
echo "$url" >"$out"
FAKE
# The fake javap prints lines in the shape of the real output for three SDKs.
cat >"$work/bin/javap" <<'FAKE'
#!/usr/bin/env bash
cat <<'TABLE'
  private static final int PREINSTRUMENTED_VERSION = 7;
        11: bipush        23
        13: ldc           #52                 // String 6.0.1_r3
        15: ldc           #54                 // String r1
        17: ldc           #56                 // String REL
        19: bipush        8
        21: invokespecial #58                 // Method org/robolectric/plugins/DefaultSdkProvider$DefaultSdk."<init>":(I)V
       207: bipush        30
       209: ldc           #97                 // String 11
       211: ldc_w         #99                 // String 6757853
       213: ldc           #56                 // String REL
       215: bipush        9
       217: invokespecial #58                 // Method org/robolectric/plugins/DefaultSdkProvider$DefaultSdk."<init>":(I)V
       319: bipush        34
       321: ldc           #123                // String 14
       323: ldc           #125                // String 10818077
       325: ldc           #56                 // String REL
       327: bipush        17
       329: invokespecial #58                 // Method org/robolectric/plugins/DefaultSdkProvider$DefaultSdk."<init>":(I)V
TABLE
FAKE
chmod +x "$work/bin/curl" "$work/bin/javap"
printf '[versions]\nrobolectric = "9.9"\n' >"$work/libs.toml"
printf '[versions]\njunit = "4"\n' >"$work/no-version.toml"

prefetch() { # catalog, repository
    PATH="$work/bin:$PATH" GRADLE_USER_HOME="${GRADLE_HOME_UNDER_TEST:-$work/no-gradle}" ROBOLECTRIC_REPOSITORY="$2" \
        bash "$here/prefetch-robolectric.sh" "$1" 2>&1
}

out=$(prefetch "$work/libs.toml" "$work/ok") || fail "prefetch failed: $out"
expected=$(for build in 11-robolectric-6757853-i7 14-robolectric-10818077-i7; do
    for ext in jar jar.sha512 pom pom.sha512; do
        echo "android-all-instrumented/$build/android-all-instrumented-$build.$ext"
    done
done | sort)
actual=$(cd "$work/ok" && find . -type f | sed 's|^\./||' | sort)
[[ $actual == "$expected" ]] || fail "prefetch wrote: $actual"

if out=$(prefetch "$work/no-version.toml" "$work/none"); then fail "a catalog without Robolectric passed"; fi
[[ $out == *'::warning::'* ]] || fail "no warning without a version: $out"

if out=$(FAKE_CURL_FAIL=/robolectric/9.9/ prefetch "$work/libs.toml" "$work/nojar"); then fail "a missing Robolectric jar passed"; fi
[[ $out == *'::warning::Could not fetch Robolectric 9.9'* ]] || fail "wrong message for a missing jar: $out"

# With the jar in the Gradle cache the table is read from it, so a Maven Central that refuses that jar changes nothing.
cached=$work/gradle/caches/modules-2/files-2.1/org.robolectric/robolectric/9.9/0123abc
mkdir -p "$cached"
echo jar >"$cached/robolectric-9.9.jar"
out=$(GRADLE_HOME_UNDER_TEST="$work/gradle" FAKE_CURL_FAIL=/robolectric/9.9/ prefetch "$work/libs.toml" "$work/cached") ||
    fail "the jar in the Gradle cache was not used: $out"
[[ $(find "$work/cached" -type f | wc -l) -eq 8 ]] || fail "not all files were fetched with a cached jar: $out"

out=$(FAKE_CURL_FAIL=-i7.pom.sha512 prefetch "$work/libs.toml" "$work/partial") || fail "one missing file failed the run"
[[ $out == *'::warning::Could not prefetch android-all-instrumented-14-robolectric-10818077-i7.pom.sha512'* ]] ||
    fail "no warning for the missing file: $out"
[[ -z $(find "$work/partial" -name '*.part' -o -name '*.pom.sha512') ]] || fail "a partial file was left behind"
[[ $(find "$work/partial" -type f | wc -l) -eq 6 ]] || fail "the other files were not fetched"

sed 's/bipush        34/bipush        33/' "$work/bin/javap" >"$work/javap-33"
mv "$work/javap-33" "$work/bin/javap"
chmod +x "$work/bin/javap"
if out=$(prefetch "$work/libs.toml" "$work/no-api"); then fail "a table without API 34 passed"; fi
[[ $out == *'does not list a runtime'* ]] || fail "wrong message for a missing API: $out"

if ((failures)); then
    echo "$failures check(s) failed"
    exit 1
fi
echo "CI script checks passed"
