#!/usr/bin/env bash
# Headless check that strut's workspace widget follows swc's `subscribe`
# feed (backlog entry strut-workspace-widget-rendered).
#
# One headless output (1920x1080, pixman). strut logs
# "[strut] status: subscribed to <runtime>/swc-ro.sock"; with no windows the
# indicator is the active workspace alone, "[1]", drawn in
# Workspaces.ActiveFg (f9 e2 af) — 0 such px before strut, > 0 with it.
# `swcmsg switch-workspace 3` makes the compositor push a frame and strut
# repaint "[3]": the active-colour count changes (different glyph) without
# waiting for any poll. `strut --no-status` draws 0 active-colour px.
#
# No VM and no GPU: headless backend + pixman renderer, ~10s. Run from the
# repo root inside `nix develop` (or via `make strut-status-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$strut" "$swcmsg"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-status-test: $b missing — run 'make build' first" >&2
        exit 1
    fi
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
strut_pid=""

stop_strut() {
    [[ -n "$strut_pid" ]] && kill "$strut_pid" 2>/dev/null || true
    [[ -n "$strut_pid" ]] && wait "$strut_pid" 2>/dev/null || true
    strut_pid=""
}

cleanup() {
    stop_strut
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "strut-status-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    for f in strut.err strut-nostatus.err; do
        [[ -f "$workdir/$f" ]] && { echo "--- $f ---" >&2; tail -30 "$workdir/$f" >&2; }
    done
    exit 1
}

colour_in() {
    local ppm="$1" rgb="$2" header
    header=$(head -n 3 "$ppm" | wc -c)
    tail -c +"$((header + 1))" "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $rgb\$" || true
}

active_px() {
    grim -t ppm -o HEADLESS-1 "$workdir/shot.ppm" || fail "grim -o HEADLESS-1 failed"
    colour_in "$workdir/shot.ppm" "$active_rgb"
}

wait_log() {
    local file="$1" text="$2"
    for _ in $(seq 1 40); do
        grep -qF "$text" "$file" && return 0
        sleep 0.25
    done
    fail "never saw '$text' in $(basename "$file")"
}

active_rgb="f9 e2 af"

echo "strut-status-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created its IPC socket"

mkdir -p "$workdir/config"
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config"

before=$(active_px)
echo "strut-status-test: before strut — active-colour px $before"
[[ "$before" -eq 0 ]] || fail "active-workspace colour on screen before strut: $before px"

# --no-status: no subscription, no indicator.
"$strut" --no-status > /dev/null 2> "$workdir/strut-nostatus.err" &
strut_pid=$!
wait_log "$workdir/strut-nostatus.err" "[strut] top panel 1920x32"
sleep 1
nostatus=$(active_px)
grep -qF "status: subscribed" "$workdir/strut-nostatus.err" && fail "--no-status still subscribed"
echo "strut-status-test: --no-status — active-colour px $nostatus"
[[ "$nostatus" -eq 0 ]] || fail "--no-status drew $nostatus active-colour px"
stop_strut

"$strut" > /dev/null 2> "$workdir/strut.err" &
strut_pid=$!
wait_log "$workdir/strut.err" "[strut] status: subscribed to $runtime_dir/swc-ro.sock"

ws1=0
for _ in $(seq 1 20); do
    ws1=$(active_px)
    [[ "$ws1" -gt 0 ]] && break
    sleep 0.25
done
echo "strut-status-test: workspace 1 — active-colour px $ws1"
[[ "$ws1" -gt 0 ]] || fail "no active-workspace ($active_rgb) pixel with strut subscribed"

"$swcmsg" switch-workspace 3 > /dev/null || fail "swcmsg switch-workspace 3 failed"
ws3=$ws1
for _ in $(seq 1 8); do
    sleep 0.1
    ws3=$(active_px)
    [[ "$ws3" -gt 0 && "$ws3" -ne "$ws1" ]] && break
done
echo "strut-status-test: workspace 3 — active-colour px $ws3"
[[ "$ws3" -gt 0 && "$ws3" -ne "$ws1" ]] || fail "indicator did not change after switch-workspace 3 ($ws1 → $ws3 px)"

kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"
echo "strut-status-test: PASS — subscribed, [1] drawn ($ws1 px), [3] after switch-workspace 3 ($ws3 px), 0 before strut and with --no-status"
