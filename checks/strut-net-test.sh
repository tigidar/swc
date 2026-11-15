#!/usr/bin/env bash
# Headless check that strut --print-net assembles the network
# widget's line from sysfs operstate/carrier, /proc/net/wireless and
# getifaddrs(3), with no Wayland connection and no compositor running —
# same assembly the panel's poll loop uses.
#
# Output is exactly one line, either "no link" or
# "<iface> [ssid] [<n> dBm] <addr>". If this box has a default route (most
# CI/dev boxes do), the line must not be "no link" and must name that
# route's interface.
#
# No VM, no compositor, no GPU: a few ms. Run from the repo root inside
# `nix develop` (or via `make strut-net-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

strut_bin="out/strut/nativeLink.dest/out"
[[ -x "$strut_bin" ]] || { echo "strut-net-test: $strut_bin missing — run 'make build' first" >&2; exit 1; }

fail() {
    echo "strut-net-test: FAIL — $*" >&2
    exit 1
}

out="$(env -u WAYLAND_DISPLAY "$strut_bin" --print-net)" \
    || fail "strut --print-net exited non-zero"

[[ "$(wc -l <<<"$out")" -eq 1 ]] || fail "expected exactly one line, got: $out"

if [[ "$out" != "no link" ]]; then
    [[ "$out" =~ ^[^\ ]+(\ [^\ ]+)?(\ -?[0-9]+\ dBm)?\ [0-9a-fA-F:.]+$ ]] \
        || fail "line does not match '<iface> [ssid] [<n> dBm] <addr>': $out"
fi

# Mirrors NetParse.defaultRouteIface: the lowest-metric row with
# Destination == 00000000 and the RTF_UP (0x1) flag.
default_iface=""
best_metric=""
while read -r iface dest _gw flags _refcnt _use metric _rest; do
    [[ "$dest" == "00000000" ]] || continue
    (( $((16#$flags)) & 1 )) || continue
    if [[ -z "$best_metric" || "$metric" -lt "$best_metric" ]]; then
        default_iface="$iface"
        best_metric="$metric"
    fi
done < <(tail -n +2 /proc/net/route 2>/dev/null || true)
if [[ -n "$default_iface" ]]; then
    [[ "$out" != "no link" ]] || fail "host has a default route ($default_iface) but strut reported 'no link'"
    [[ "$out" == "$default_iface "* ]] || fail "expected the default-route interface '$default_iface' first, got: $out"
fi

echo "strut-net-test: PASS — $out"
