#!/usr/bin/env bash
# desktop-config.nix must only invoke swcmsg subcommands that
# swcmsg actually accepts. No compositor needed: every $SWCMSG invocation
# in nix/modules/desktop-config.nix is extracted and run against the real
# swcmsg binary with no socket present. swcmsg validates the subcommand
# (buildJson) before it ever tries to connect, so a bad subcommand name
# prints its usage text and a valid one fails later with "cannot connect" —
# this check treats the former as FAIL and the latter as PASS.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

swcmsg="out/swcmsg/nativeLink.dest/out"
[[ -x "$swcmsg" ]] || { echo "apply-live-names-test: $swcmsg missing — run 'make build' first" >&2; exit 1; }

runtime_dir="$(mktemp -d)"
trap 'rm -rf "$runtime_dir"' EXIT

status=0
while IFS= read -r invocation; do
    rest="${invocation#\$SWCMSG}"
    read -ra args <<< "$rest"
    out="$(XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" "${args[@]}" 2>&1 >/dev/null || true)"
    if grep -q "Usage:" <<< "$out"; then
        echo "apply-live-names-test: FAIL — '${args[*]}' is not a recognised swcmsg subcommand: $out" >&2
        status=1
    elif grep -q "cannot connect" <<< "$out"; then
        echo "apply-live-names-test: '${args[*]}' — valid subcommand"
    else
        echo "apply-live-names-test: FAIL — '${args[*]}' produced unexpected output: $out" >&2
        status=1
    fi
done < <(grep -oE '\$SWCMSG +[^|]+' nix/modules/desktop-config.nix)

[[ "$status" -eq 0 ]] || exit 1
echo "apply-live-names-test: PASS — every \$SWCMSG invocation in desktop-config.nix is a real swcmsg subcommand"
