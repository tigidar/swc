#!/usr/bin/env bash
# Headless check that `usableArea` on `OutputInfoResponse` and
# `geometry` on `WindowInfo` are both live over IPC.
#
# strut (checks/../strut, a layer-shell client) docks a 32px exclusive-zone
# panel on the top edge of a single headless output. Before its layer surface
# commits, `swcmsg list-outputs` must report HEADLESS-1's usable area as the
# full output (0,0 1920x1080); once strut's exclusive zone is applied,
# usable area must shrink by exactly the zone (0,32 1920x1048) — the same
# computation `arrangeAllLayers` already makes internally (verified end to
# end for the first time). A window mapped while strut
# runs must report a `geometry` that lies inside what is left (y >= 32).
# Killing strut must restore the full-output usable area.
#
# No VM and no GPU: headless backend + pixman renderer, ~10s. Run from the
# repo root inside `nix develop` (or via `make usable-area-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$swcmsg" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "usable-area-test: $b missing — run 'make build' first" >&2
        exit 1
    fi
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
strut_pid=""
client_pid=""

stop_session() {
    [[ -n "$client_pid" ]] && kill "$client_pid" 2>/dev/null || true
    [[ -n "$strut_pid" ]] && kill "$strut_pid" 2>/dev/null || true
    [[ -n "$strut_pid" ]] && wait "$strut_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    client_pid=""
    strut_pid=""
    compositor_pid=""
}

cleanup() {
    stop_session
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "usable-area-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    exit 1
}

echo "usable-area-test: building the probe client"
cc -o "$workdir/solid-client" \
    checks/solid-client.c \
    strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
    -Istrutlib/resources/scala-native/protocols \
    $(pkg-config --cflags --libs wayland-client)

echo "usable-area-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"
[[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created the IPC socket"

export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0

# ── Baseline: no layer-shell client, usable area is the full output ──
"$swcmsg" list-outputs > "$workdir/list-before.out" || fail "swcmsg list-outputs failed"
grep -q '"name":"HEADLESS-1".*"usableArea":{"x":0,"y":0,"width":1920,"height":1080}' "$workdir/list-before.out" \
    || fail "baseline usableArea is not the full output: $(cat "$workdir/list-before.out")"
echo "usable-area-test: baseline — $(cat "$workdir/list-before.out")"

# ── strut docks a 32px exclusive-zone panel on the top edge ──
"$strut" --edge top --thickness 32 > "$workdir/strut.out" 2> "$workdir/strut.err" &
strut_pid=$!

for _ in $(seq 1 40); do
    grep -q '^\[layer-shell\] new surface: strut$' "$workdir/compositor.log" && break
    sleep 0.25
done
grep -q '^\[layer-shell\] new surface: strut$' "$workdir/compositor.log" \
    || fail "compositor never logged strut's layer surface: $(cat "$workdir/strut.err")"

# The exclusive zone is applied on strut's first (bufferless) surface commit,
# inside the same roundtrip that gets it its initial configure — poll rather
# than assume a fixed delay.
usable_shrunk=""
for _ in $(seq 1 40); do
    "$swcmsg" list-outputs > "$workdir/list-strut.out" 2>/dev/null || true
    if grep -q '"name":"HEADLESS-1".*"usableArea":{"x":0,"y":32,"width":1920,"height":1048}' "$workdir/list-strut.out"; then
        usable_shrunk=1
        break
    fi
    sleep 0.25
done
[[ -n "$usable_shrunk" ]] || fail "usableArea never shrank to 0,32 1920x1048 with strut docked: $(cat "$workdir/list-strut.out")"
echo "usable-area-test: strut docked — $(cat "$workdir/list-strut.out")"

# ── A window mapped while strut runs tiles inside the shrunk usable area ──
"$workdir/solid-client" > "$workdir/client.out" 2> "$workdir/client.err" &
client_pid=$!
for _ in $(seq 1 40); do
    grep -q '^MAPPED' "$workdir/client.out" && break
    sleep 0.25
done
grep -q '^MAPPED' "$workdir/client.out" || fail "client never mapped: $(cat "$workdir/client.err")"
sleep 0.5 # let the tile retile settle

"$swcmsg" list-windows > "$workdir/windows.out" || fail "swcmsg list-windows failed"
geom_y=$(grep -oE '"geometry":\{"x":[0-9]+,"y":([0-9]+)' "$workdir/windows.out" | grep -oE '[0-9]+$' | head -1)
[[ -n "$geom_y" ]] || fail "swcmsg list-windows has no geometry: $(cat "$workdir/windows.out")"
[[ "$geom_y" -ge 32 ]] || fail "window geometry y=$geom_y is above the usable area (strut reserves y<32): $(cat "$workdir/windows.out")"
echo "usable-area-test: mapped window geometry y=$geom_y lies inside the usable area — $(cat "$workdir/windows.out")"

# ── Killing strut restores the full-output usable area ──
kill "$strut_pid" 2>/dev/null || true
wait "$strut_pid" 2>/dev/null || true
strut_pid=""

usable_restored=""
for _ in $(seq 1 40); do
    "$swcmsg" list-outputs > "$workdir/list-after.out" 2>/dev/null || true
    if grep -q '"name":"HEADLESS-1".*"usableArea":{"x":0,"y":0,"width":1920,"height":1080}' "$workdir/list-after.out"; then
        usable_restored=1
        break
    fi
    sleep 0.25
done
[[ -n "$usable_restored" ]] || fail "usableArea never restored to the full output after strut exited: $(cat "$workdir/list-after.out")"
echo "usable-area-test: strut killed — $(cat "$workdir/list-after.out")"

echo "usable-area-test: PASS — usableArea shrinks by strut's exclusive zone and restores on exit; window geometry lies inside it"
