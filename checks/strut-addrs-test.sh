#!/usr/bin/env bash
# Headless check that strut --list-addrs walks getifaddrs(3)
# directly, with no Wayland connection and no compositor running.
#
# `env -u WAYLAND_DISPLAY strut --list-addrs` must exit 0, print
# "lo inet 127.0.0.1" (every Linux box has a loopback), and if
# /proc/net/if_inet6 lists lo, also "lo inet6 ::1". Every printed line must
# match `^[^ ]+ inet6? [0-9a-f.:]+(%[^ ]+)?$`.
#
# No VM, no compositor, no GPU: a few ms. Run from the repo root inside
# `nix develop` (or via `make strut-addrs-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

strut_bin="out/strut/nativeLink.dest/out"
[[ -x "$strut_bin" ]] || { echo "strut-addrs-test: $strut_bin missing — run 'make build' first" >&2; exit 1; }

fail() {
    echo "strut-addrs-test: FAIL — $*" >&2
    exit 1
}

out="$(env -u WAYLAND_DISPLAY "$strut_bin" --list-addrs)" \
    || fail "strut --list-addrs exited non-zero"

grep -qF "lo inet 127.0.0.1" <<<"$out" \
    || fail "expected 'lo inet 127.0.0.1', got: $out"

if grep -qF " lo" /proc/net/if_inet6 2>/dev/null; then
    grep -qF "lo inet6 ::1" <<<"$out" \
        || fail "/proc/net/if_inet6 lists lo but output has no 'lo inet6 ::1', got: $out"
fi

while IFS= read -r line; do
    [[ "$line" =~ ^[^\ ]+\ inet6?\ [0-9a-f.:]+(%[^\ ]+)?$ ]] \
        || fail "line does not match the expected shape: $line"
done <<<"$out"

echo "strut-addrs-test: PASS — $(wc -l <<<"$out") address line(s):"
echo "$out"
