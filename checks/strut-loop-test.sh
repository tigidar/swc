#!/usr/bin/env bash
# Headless check of strut's poll(2) loop over the Wayland fd, its
# 1 Hz timerfd and its SIGUSR1/SIGUSR2 self-pipe.
#
# strut's binary lives at out/strut/nativeLink.dest/out, so its `comm` is
# "out" — `pkill -USR1 -x strut` (the form every bar, and SWC's own chord,
# uses) would never find it. Run it through a symlink named `strut` in the
# workdir instead, so both `comm` and the operator's `pkill -x strut` form are
# exercised for real.
#
# No VM and no GPU: headless backend + pixman renderer, ~6s. Run from the repo
# root inside `nix develop` (or via `make strut-loop-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut_bin="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut_bin"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-loop-test: $b missing — run 'make build' first" >&2
        exit 1
    fi
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
strut_pid=""

ln -s "$root/$strut_bin" "$workdir/strut"

stop_session() {
    [[ -n "$strut_pid" ]] && kill "$strut_pid" 2>/dev/null || true
    [[ -n "$strut_pid" ]] && wait "$strut_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    strut_pid=""
    compositor_pid=""
}

cleanup() {
    stop_session
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "strut-loop-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    echo "--- strut log ---" >&2
    tail -30 "$workdir/strut.err" >&2
    exit 1
}

echo "strut-loop-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"

export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0

echo "strut-loop-test: starting strut (comm=strut) with --log-loop"
"$workdir/strut" --log-loop > "$workdir/strut.out" 2> "$workdir/strut.err" &
strut_pid=$!

for _ in $(seq 1 40); do
    grep -q '^\[layer-shell\] new surface: strut$' "$workdir/compositor.log" && break
    sleep 0.25
done
grep -q '^\[layer-shell\] new surface: strut$' "$workdir/compositor.log" \
    || fail "compositor never logged strut's layer surface"

surfaces=$(grep -c '^\[layer-shell\] new surface: strut$' "$workdir/compositor.log")
[[ "$surfaces" -eq 1 ]] || fail "expected exactly one layer surface, saw $surfaces"

# ── 1 Hz tick: >= 3 ticks after 3.5s ──
sleep 3.5
ticks=$(grep -c '^\[strut\] tick ' "$workdir/strut.err" || true)
[[ "$ticks" -ge 3 ]] || fail "expected >= 3 '[strut] tick' lines after 3.5s, saw $ticks: $(cat "$workdir/strut.err")"
echo "strut-loop-test: $ticks ticks logged in 3.5s"

kill -0 "$strut_pid" 2>/dev/null || fail "strut died before the signal checks"

# ── SIGUSR1 toggles, strut stays alive ──
pkill -USR1 -x strut
toggle_seen=""
for _ in $(seq 1 20); do
    [[ "$(grep -c '^\[strut\] signal: toggle$' "$workdir/strut.err" || true)" -eq 1 ]] && { toggle_seen=1; break; }
    sleep 0.25
done
[[ -n "$toggle_seen" ]] || fail "expected exactly one '[strut] signal: toggle' line: $(cat "$workdir/strut.err")"
kill -0 "$strut_pid" 2>/dev/null || fail "strut died after SIGUSR1"
echo "strut-loop-test: SIGUSR1 toggled, strut still alive"

# ── SIGUSR2 reloads, strut stays alive ──
pkill -USR2 -x strut
reload_seen=""
for _ in $(seq 1 20); do
    [[ "$(grep -c '^\[strut\] signal: reload$' "$workdir/strut.err" || true)" -eq 1 ]] && { reload_seen=1; break; }
    sleep 0.25
done
[[ -n "$reload_seen" ]] || fail "expected exactly one '[strut] signal: reload' line: $(cat "$workdir/strut.err")"
kill -0 "$strut_pid" 2>/dev/null || fail "strut died after SIGUSR2"
echo "strut-loop-test: SIGUSR2 reloaded, strut still alive"

# ── Killing the compositor makes strut exit within 2s (display hang-up) ──
kill "$compositor_pid" 2>/dev/null || true
wait "$compositor_pid" 2>/dev/null || true
compositor_pid=""

exited=""
for _ in $(seq 1 8); do
    kill -0 "$strut_pid" 2>/dev/null || { exited=1; break; }
    sleep 0.25
done
[[ -n "$exited" ]] || fail "strut did not exit within 2s of the compositor dying"
wait "$strut_pid" 2>/dev/null || true
strut_pid=""
echo "strut-loop-test: strut exited within 2s of the compositor's display hang-up"

echo "strut-loop-test: PASS — 1Hz tick, SIGUSR1/SIGUSR2 self-pipe, and display hang-up all observed on the poll loop"
