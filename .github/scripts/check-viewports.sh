#!/usr/bin/env bash
# Checks the `viewports` input of a manual Android run before any setup, so that a mistyped value fails in seconds
# instead of after the build and the emulator boot, or renders nothing and passes.
# Accepted: empty (all six), `none` (skip that matrix), or some of the six viewports, space separated.
set -euo pipefail

value=${1-}
viewport='(360x800|540x900|600x900|720x960|800x360|840x960)'
list="^ *$viewport( +$viewport)* *\$"

if [[ -z $value || $value == none || $value =~ $list ]]; then
    printf 'viewports accepted: %q\n' "$value"
    exit 0
fi
# %q keeps a value with line breaks on one line, so it cannot add workflow commands of its own.
printf '::error title=Invalid viewports input::%q is not accepted. Leave it empty (all six), use none, or name some of 360x800 540x900 600x900 720x960 800x360 840x960, space separated.\n' "$value"
exit 1
