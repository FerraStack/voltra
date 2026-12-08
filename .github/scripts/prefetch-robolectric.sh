#!/usr/bin/env bash
# Fetches the Android runtime jars that Robolectric downloads at test time, with curl's own retries and a stall limit,
# into ~/.m2 in the layout Robolectric reads. Their names are not written here: they are read from the SDK table inside
# the Robolectric version that the version catalog names, so an upgrade needs no edit. Needs curl and javap.
# That jar is taken from the Gradle cache when the build has already resolved it, and downloaded otherwise.
#
# Usage: prefetch-robolectric.sh <libs.versions.toml>
#
# Best effort. A runtime file that cannot be fetched is warned about and left to Robolectric. A table that cannot be
# read ends with a non-zero status, which the workflow tolerates.
set -euo pipefail

catalog=${1:?usage: prefetch-robolectric.sh <libs.versions.toml>}
maven=https://repo1.maven.org/maven2/org/robolectric
repository=${ROBOLECTRIC_REPOSITORY:-$HOME/.m2/repository/org/robolectric}
# The API levels the unit tests name in @Config(sdk = ...).
apis="30 34"

give_up() {
    echo "::warning::$1; Robolectric will download what it needs"
    exit 1
}

# Fetches $1 to $2. The file is moved into place only when complete.
fetch() {
    [[ -s $2 ]] && return 0
    mkdir -p "$(dirname "$2")"
    if curl --fail --silent --show-error --location \
        --connect-timeout 30 --speed-limit 51200 --speed-time 30 \
        --retry 5 --retry-all-errors --retry-delay 15 --retry-max-time 120 \
        --output "$2.part" "$1"; then
        mv "$2.part" "$2"
    else
        rm -f "$2.part"
        return 1
    fi
}

version=$(sed -n 's/^robolectric *= *"\([^"]*\)".*/\1/p' "$catalog")
[[ $version =~ ^[0-9A-Za-z.-]+$ ]] || give_up "No single robolectric version in $catalog"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
modules=${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1
jar=
for cached in "$modules/org.robolectric/robolectric/$version"/*/"robolectric-$version.jar"; do
    if [[ -s $cached ]]; then jar=$cached; fi
done
if [[ -z $jar ]]; then
    jar=$work/robolectric.jar
    fetch "$maven/robolectric/$version/robolectric-$version.jar" "$jar" || give_up "Could not fetch Robolectric $version"
fi
table=$(javap -c -p -constants -classpath "$jar" org.robolectric.plugins.DefaultSdkProvider) ||
    give_up "Could not read the SDK table of Robolectric $version"

# Each SDK is built as DefaultSdk(apiLevel, androidVersion, buildNumber, codeName, javaVersion): the five constants
# loaded right before the constructor call.
builds=$(awk -v apis="$apis" '
    BEGIN { split(apis, list, " "); for (i in list) wanted[list[i]] = 1 }
    /PREINSTRUMENTED_VERSION = [0-9]+;/ { instrumented = $NF; sub(/;/, "", instrumented) }
    $2 == "bipush" || $2 == "sipush" { constant[++n] = $3 }
    $2 ~ /^iconst_/ { constant[++n] = substr($2, 8) }
    $2 ~ /^ldc/ && /\/\/ String / { value = $0; sub(/.*\/\/ String /, "", value); constant[++n] = value }
    /DefaultSdk\."<init>"/ && instrumented != "" && (constant[n - 4] in wanted) {
        print constant[n - 3] "-robolectric-" constant[n - 2] "-i" instrumented
    }
' <<<"$table")

read -r -a wanted <<<"$apis"
[[ $(grep -c '^[0-9A-Za-z._-]*-robolectric-[0-9A-Za-z._-]*-i[0-9]*$' <<<"$builds") -eq ${#wanted[@]} ]] ||
    give_up "Robolectric $version does not list a runtime for each of the APIs $apis"

echo "Robolectric $version, APIs $apis: $(tr '\n' ' ' <<<"$builds")"
while read -r build; do
    for ext in jar jar.sha512 pom pom.sha512; do
        name="android-all-instrumented-$build.$ext"
        if fetch "$maven/android-all-instrumented/$build/$name" "$repository/android-all-instrumented/$build/$name"; then
            echo "have $name"
        else
            echo "::warning::Could not prefetch $name; Robolectric will download it"
        fi
    done
done <<<"$builds"
