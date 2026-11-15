#!/usr/bin/env bash
# Headless check that `strut --probe <kind>` runs each
# widget family's reader with no Wayland connection and no compositor
# running, and prints the compact line then the detail lines. This is the
# shared shell contract every (b) half reuses — append this script's kind
# list as each family lands its own probe.
#
# For every kind below, `strut --probe <kind>` must exit 0 and print at
# least one line. An unknown kind must exit 2.
#
# No VM, no compositor, no GPU: a couple of seconds (the cpu probe waits
# one poll interval between its two samples). Run from the repo root inside
# `nix develop` (or via `make strut-probe-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

strut_bin="out/strut/nativeLink.dest/out"
[[ -x "$strut_bin" ]] || { echo "strut-probe-test: $strut_bin missing — run 'make build' first" >&2; exit 1; }

fail() {
    echo "strut-probe-test: FAIL — $*" >&2
    exit 1
}

kinds=(cpu cpufreq memory disk diskio netio pressure hwmon power backlight locks display radio usb audio system)

for kind in "${kinds[@]}"; do
    out="$(env -u WAYLAND_DISPLAY "$strut_bin" --probe "$kind")" \
        || fail "strut --probe $kind exited non-zero"
    [[ -n "$out" ]] || fail "strut --probe $kind printed nothing"
    echo "strut-probe-test: $kind — $(wc -l <<<"$out") line(s), first: $(head -1 <<<"$out")"
done

set +e
env -u WAYLAND_DISPLAY "$strut_bin" --probe bogus-kind >/dev/null 2>&1
rc=$?
set -e
[[ "$rc" -eq 2 ]] || fail "strut --probe bogus-kind expected exit 2, got $rc"

echo "strut-probe-test: PASS — ${#kinds[@]} kind(s), unknown kind exits 2"
