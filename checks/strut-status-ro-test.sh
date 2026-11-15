#!/usr/bin/env bash
# Headless check that strut's status source subscribes on swc-ro.sock only
# (ADR compositor-adr-0003 decision 8).
#
# The compositor runs with SWC_CONFIG {"ipcSockets":{"swc.sock":"off",
# "swc-ctl.sock":"off"}}, so swc-ro.sock (Observe) is the only IPC socket;
# the check waits for it, never for swc.sock. strut, started as in
# strut-status-test (the workspace widget is on by default), must log
# "[strut] status source: subscribed on swc-ro.sock tier=observe" within 3 s
# — the tier read from the reply envelope — and the compositor log must
# have no "[ipc] ALARM" line (strut sent nothing the socket denies).
#
# No VM and no GPU: headless backend + pixman renderer, ~5s. Run from the
# repo root inside `nix develop` (or via `make strut-status-ro-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-status-ro-test: $b missing — run 'make build' first" >&2
        exit 1
    fi
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
strut_pid=""

cleanup() {
    [[ -n "$strut_pid" ]] && kill "$strut_pid" 2>/dev/null || true
    [[ -n "$strut_pid" ]] && wait "$strut_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "strut-status-ro-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    [[ -f "$workdir/strut.err" ]] && { echo "--- strut.err ---" >&2; tail -30 "$workdir/strut.err" >&2; }
    exit 1
}

cfg="$workdir/swc.json"
printf '{"ipcSockets":{"swc.sock":"off","swc-ctl.sock":"off"}}' > "$cfg"

echo "strut-status-ro-test: starting compositor (headless, pixman, swc-ro.sock only)"
SWC_CONFIG="$cfg" XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc-ro.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/swc-ro.sock" ]] || fail "compositor never created swc-ro.sock"
[[ -S "$runtime_dir/swc.sock" ]] && fail "swc.sock exists, expected off"
[[ -S "$runtime_dir/swc-ctl.sock" ]] && fail "swc-ctl.sock exists, expected off"

mkdir -p "$workdir/config"
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config"

"$strut" > /dev/null 2> "$workdir/strut.err" &
strut_pid=$!

want="[strut] status source: subscribed on swc-ro.sock tier=observe"
seen=""
for _ in $(seq 1 12); do
    grep -qF "$want" "$workdir/strut.err" && { seen=1; break; }
    sleep 0.25
done
[[ -n "$seen" ]] || fail "never saw '$want' within 3 s"

kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"
grep -qF "[ipc] ALARM" "$workdir/compositor.log" && fail "compositor raised an IPC alarm"
echo "strut-status-ro-test: PASS — subscribed on swc-ro.sock tier=observe with swc.sock and swc-ctl.sock off, no [ipc] ALARM"
