#!/usr/bin/env bash
# Headless check that every output shows its own region of the layout
# and sits where the config puts it.
#
# Two virtual outputs side by side. A solid magenta client (checks/solid-client.c)
# is mapped on output 2's workspace; `grim -o HEADLESS-2` must contain its pixels
# and `grim -o HEADLESS-1` must not. Before this was fixed, every scene output stayed at
# layout (0,0): HEADLESS-2 showed HEADLESS-1's content and the client was visible
# nowhere. The swcmsg state was right all along, so the VM multi-monitor test
# passed with the bug present.
#
# Second case: SWC_CONFIG puts HEADLESS-2 at (0,1080), below
# HEADLESS-1. The compositor must log `output HEADLESS-2 at 0,1080`, the client
# must still show on HEADLESS-2 only, and a grim of the whole layout
# (0,0 1920x2160) must be HEADLESS-1's image above HEADLESS-2's. Third case:
# only HEADLESS-2 fixed; wlroots moves the auto-placed HEADLESS-1 and the core
# must log the move. Fourth case: HEADLESS-2 at transform "90" is a
# 1080x1920 output — grim, the state line and the tiled client's configure
# must all be portrait. The DPMS off/on commits keep the transform: checked
# against wlroots by checks/dpms-transform-probe.c (swc only wakes from DPMS
# on real input, which the headless backend has none of).
#
# Fifth case: HEADLESS-1 at x=9000, beyond the old fixed 8192x8192
# background rect, must show the background colour in every pixel.
#
# Sixth case: HEADLESS-2 at scale 2.0 halves its effective size —
# the state line and `swcmsg list-outputs` must report 960x540 — while
# `grim -o HEADLESS-2` stays 1920x1080 (physical pixels; grim is not scale-aware).
#
# Seventh case: HEADLESS-2 mirrors HEADLESS-1 — a second scene
# output at HEADLESS-1's layout position, no workspace of its own. `grim -o`
# on both must be byte-identical and `swcmsg list-outputs` must report one
# output only (HEADLESS-1; the core never saw HEADLESS-2).
#
# No VM and no GPU: headless backend + pixman renderer, ~10s. Run from the repo
# root inside `nix develop` (or via `make output-content-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    if [[ ! -x "$b" ]]; then
        echo "output-content-test: $b missing — run 'make build' first" >&2
        exit 1
    fi
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
client_pid=""

stop_session() {
    [[ -n "$client_pid" ]] && kill "$client_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    client_pid=""
    compositor_pid=""
}

# A fresh runtime dir per case: no stale wayland-0 / swc.sock from the last one.
new_runtime_dir() {
    rm -rf "$runtime_dir"
    runtime_dir="$(mktemp -d)"
    chmod 700 "$runtime_dir"
    export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0
}

cleanup() {
    stop_session
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "output-content-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    exit 1
}

echo "output-content-test: building the probe client"
cc -o "$workdir/solid-client" \
    checks/solid-client.c \
    strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
    -Istrutlib/resources/scala-native/protocols \
    $(pkg-config --cflags --libs wayland-client)
cc -o "$workdir/dpms-transform-probe" checks/dpms-transform-probe.c -DWLR_USE_UNSTABLE \
    $(pkg-config --cflags --libs wlroots-0.19 wayland-server)

# Count the client's pixels (R=ff G=00 B=ff) in a PPM file.
magenta_in() {
    local ppm="$1" header
    header=$(head -n 3 "$ppm" | wc -c) # "P6\n<w> <h>\n255\n"
    tail -c +"$((header + 1))" "$ppm" | od -An -v -tx1 -w3 | grep -c '^ ff 00 ff$' || true
}

# Count the client's pixels in one output's screenshot.
magenta_pixels() {
    local ppm="$workdir/$1.ppm"
    grim -t ppm -o "$1" "$ppm" || fail "grim -o $1 failed"
    magenta_in "$ppm"
}

# Start the compositor ($1 = SWC_CONFIG path, empty = none), map the client on
# output 2's workspace, and check it shows on HEADLESS-2 and not on HEADLESS-1.
run_case() {
    local config="$1"
    new_runtime_dir
    echo "output-content-test: starting compositor (headless, pixman, 2 virtual outputs${config:+, SWC_CONFIG=$config})"
    XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=2 WLR_RENDERER=pixman WLR_LOG=error \
        SWC_CONFIG="${config:-$workdir/no-such-config.json}" \
        "$binary" > "$workdir/compositor.log" 2>&1 &
    compositor_pid=$!

    for _ in $(seq 1 60); do
        [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && break
        sleep 0.25
    done
    [[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"
    [[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created the IPC socket"

    # focus-output warps the cursor to output 2; a new toplevel maps on the output
    # under the cursor, i.e. on output 2's active workspace.
    "$swcmsg" focus-output 1 > "$workdir/focus.out"
    grep -q '"type":"ok"' "$workdir/focus.out" || fail "swcmsg focus-output 1: $(cat "$workdir/focus.out")"

    : > "$workdir/client.out"
    "$workdir/solid-client" > "$workdir/client.out" 2> "$workdir/client.err" &
    client_pid=$!
    for _ in $(seq 1 40); do
        grep -q '^MAPPED' "$workdir/client.out" && break
        sleep 0.25
    done
    grep -q '^MAPPED' "$workdir/client.out" || fail "client never mapped: $(cat "$workdir/client.err")"
    echo "output-content-test: client $(cat "$workdir/client.out")"
    sleep 1 # let both outputs render a frame with the client in it

    local on_1 on_2
    on_2=$(magenta_pixels HEADLESS-2)
    on_1=$(magenta_pixels HEADLESS-1)
    echo "output-content-test: client pixels on HEADLESS-1=$on_1 HEADLESS-2=$on_2"

    [[ "$on_2" -gt 0 ]] || fail "HEADLESS-2 does not show the client mapped on its workspace"
    [[ "$on_1" -eq 0 ]] || fail "HEADLESS-1 shows the client of HEADLESS-2's workspace"
}

# ── Case 1: no config — outputs extend left to right (add_auto) ──
run_case ""
grep -q '^\[compositor\] output HEADLESS-1 at 0,0$' "$workdir/compositor.log" || fail "HEADLESS-1 not logged at 0,0"
grep -q '^\[compositor\] output HEADLESS-2 at 1920,0$' "$workdir/compositor.log" || fail "HEADLESS-2 not logged at 1920,0"
grep -q '^\[compositor\] output HEADLESS-2 state enabled=1 size=1920x1080$' "$workdir/compositor.log" \
    || fail "HEADLESS-2 state line is not size=1920x1080 without a config"
grep -q '^CONFIGURE 1920x' "$workdir/client.out" || fail "client not tiled full-width on a 1920x1080 output: $(cat "$workdir/client.out")"
echo "output-content-test: no config — $(grep -h '^\[compositor\] output HEADLESS-[12] at' "$workdir/compositor.log" | tr '\n' ';')"
stop_session

# ── Case 2: HEADLESS-2 configured at (0,1080), below HEADLESS-1 ──
# HEADLESS-1 is pinned at (0,0) too: wlroots re-places every auto-configured
# output to the right of the rightmost fixed one (case 3).
cat > "$workdir/config.json" <<'JSON'
{"outputs":{"HEADLESS-1":{"position":{"x":0,"y":0}},"HEADLESS-2":{"mode":null,"position":{"x":0,"y":1080},"scale":1.0,"transform":"normal"}}}
JSON
run_case "$workdir/config.json"
grep -q '^\[compositor\] output HEADLESS-1 at 0,0$' "$workdir/compositor.log" || fail "HEADLESS-1 not logged at 0,0"
grep -q '^\[compositor\] output HEADLESS-2 at 0,1080$' "$workdir/compositor.log" || fail "HEADLESS-2 not logged at 0,1080"
echo "output-content-test: positioned — $(grep -h '^\[compositor\] output HEADLESS-[12] at' "$workdir/compositor.log" | tr '\n' ';')"

# The whole layout, 1920x2160: its top half must be HEADLESS-1's image and its
# bottom half HEADLESS-2's (with the client), byte for byte.
grim -t ppm -g "0,0 1920x2160" "$workdir/layout.ppm" || fail "grim -g of the full layout failed"
size=$(sed -n 2p "$workdir/layout.ppm")
[[ "$size" == "1920 2160" ]] || fail "full-layout grim is $size, not 1920 2160"
pixels() { tail -c +"$(( $(head -n 3 "$1" | wc -c) + 1 ))" "$1"; }
half=$((1920 * 1080 * 3))
pixels "$workdir/layout.ppm" > "$workdir/layout.raw"
head -c "$half" "$workdir/layout.raw" > "$workdir/top.raw"
tail -c +"$((half + 1))" "$workdir/layout.raw" > "$workdir/bottom.raw"
pixels "$workdir/HEADLESS-1.ppm" > "$workdir/out1.raw"
pixels "$workdir/HEADLESS-2.ppm" > "$workdir/out2.raw"
top=$(od -An -v -tx1 -w3 "$workdir/top.raw" | grep -c '^ ff 00 ff$' || true)
bottom=$(od -An -v -tx1 -w3 "$workdir/bottom.raw" | grep -c '^ ff 00 ff$' || true)
echo "output-content-test: full layout 1920x2160 client pixels top=$top bottom=$bottom"
[[ "$bottom" -gt 0 ]] || fail "the client is not in the bottom half of the layout (HEADLESS-2 at 0,1080)"
[[ "$top" -eq 0 ]] || fail "the client is in the top half of the layout (HEADLESS-1's region)"
cmp -s "$workdir/top.raw" "$workdir/out1.raw" || fail "top half of the layout is not HEADLESS-1's image"
cmp -s "$workdir/bottom.raw" "$workdir/out2.raw" || fail "bottom half of the layout is not HEADLESS-2's image"
echo "output-content-test: full layout = HEADLESS-1 above HEADLESS-2 (both halves byte-identical to grim -o)"
stop_session

# ── Case 3: only HEADLESS-2 fixed — wlroots moves auto-placed HEADLESS-1 ──
# output_layout_reconfigure puts auto outputs right of the rightmost fixed
# one: HEADLESS-1 goes from (0,0) to (1920,1080), and the core must follow.
cat > "$workdir/config.json" <<'JSON'
{"outputs":{"HEADLESS-2":{"position":{"x":0,"y":1080}}}}
JSON
run_case "$workdir/config.json"
grep -q '^\[compositor\] output HEADLESS-1 moved to 1920,1080$' "$workdir/compositor.log" \
    || fail "the core was not told that wlroots moved HEADLESS-1 to 1920,1080"
grim -t ppm -g "1920,1080 1920x1080" "$workdir/moved.ppm" || fail "nothing at 1920,1080 (HEADLESS-1)"
cmp -s <(pixels "$workdir/moved.ppm") <(pixels "$workdir/HEADLESS-1.ppm") \
    || fail "the layout at 1920,1080 is not HEADLESS-1's image"
echo "output-content-test: mixed — $(grep -h '^\[compositor\] output HEADLESS-[12] \(at\|moved\)' "$workdir/compositor.log" | tr '\n' ';')"

stop_session

# ── Case 4: HEADLESS-2 rotated (transform "90") ──
cat > "$workdir/config.json" <<'JSON'
{"outputs":{"HEADLESS-2":{"transform":"90"}}}
JSON
run_case "$workdir/config.json"
size=$(sed -n 2p "$workdir/HEADLESS-2.ppm")
[[ "$size" == "1080 1920" ]] || fail "grim -o HEADLESS-2 is $size, not 1080 1920"
grep -q '^\[compositor\] output HEADLESS-2 state enabled=1 size=1080x1920$' "$workdir/compositor.log" \
    || fail "state line for HEADLESS-2 is not size=1080x1920: $(grep 'HEADLESS-2 state' "$workdir/compositor.log")"
configure=$(grep -m1 '^CONFIGURE ' "$workdir/client.out" | cut -d' ' -f2) || true
[[ -n "$configure" ]] || fail "client printed no non-zero configure: $(cat "$workdir/client.out")"
cw=${configure%x*}; ch=${configure#*x}
[[ "$ch" -gt "$cw" ]] || fail "tiled client on the rotated output is ${cw}x${ch}, not taller than wide"
echo "output-content-test: rotated — grim -o HEADLESS-2 ${size/ /x}; $(grep -h 'HEADLESS-2 state' "$workdir/compositor.log"); client configure ${cw}x${ch}"
stop_session

# DPMS off/on (Main.setOutputsEnabled's commits) keeps the transform.
WLR_RENDERER=pixman "$workdir/dpms-transform-probe" > "$workdir/dpms.out" 2>&1 \
    || { cat "$workdir/dpms.out" >&2; fail "transform lost across DPMS off/on"; }
echo "output-content-test: $(tail -1 "$workdir/dpms.out") ($(grep -c 'enabled=1 transform=1 .* effective=1080x1920' "$workdir/dpms.out") enabled steps at transform 90, 1080x1920)"

# ── Case 5: an output beyond x=8192 shows the background ──
# The background used to be a fixed 8192x8192 rect at 0,0: beast's eDP-1 at
# x 6000..9840 showed it for 2192 px and black after. HEADLESS-1 at x=9000
# holds no window, so every pixel of its grab must be the background colour.
cat > "$workdir/config.json" <<'JSON'
{"outputs":{"HEADLESS-1":{"position":{"x":9000,"y":0}},"HEADLESS-2":{"position":{"x":0,"y":0}}}}
JSON
run_case "$workdir/config.json"
grep -q '^\[compositor\] output HEADLESS-1 at 9000,0$' "$workdir/compositor.log" || fail "HEADLESS-1 not logged at 9000,0"
size=$(sed -n 2p "$workdir/HEADLESS-1.ppm")
[[ "$size" == "1920 1080" ]] || fail "grim -o HEADLESS-1 is $size, not 1920 1080"
bg=$(tail -c +"$(( $(head -n 3 "$workdir/HEADLESS-1.ppm" | wc -c) + 1 ))" "$workdir/HEADLESS-1.ppm" \
    | od -An -v -tx1 -w3 | grep -c '^ 26 26 33$' || true)
echo "output-content-test: beyond 8192 — $(grep -h '^\[compositor\] background' "$workdir/compositor.log" | tail -1 | sed 's/^\[compositor\] //'); HEADLESS-1 at 9000,0 background pixels $bg of $((1920 * 1080))"
[[ "$bg" -eq $((1920 * 1080)) ]] \
    || fail "HEADLESS-1 at x=9000 shows the background in $bg of $((1920 * 1080)) pixels: $(tail -c +"$(( $(head -n 3 "$workdir/HEADLESS-1.ppm" | wc -c) + 1 ))" "$workdir/HEADLESS-1.ppm" | od -An -v -tx1 -w3 | sort | uniq -c | sort -rn | head -3 | tr '\n' ';')"
stop_session

# ── Case 6: HEADLESS-2 at scale 2.0 ──
cat > "$workdir/config.json" <<'JSON'
{"outputs":{"HEADLESS-2":{"scale":2.0}}}
JSON
run_case "$workdir/config.json"
grep -q '^\[compositor\] output HEADLESS-2 state enabled=1 size=960x540$' "$workdir/compositor.log" \
    || fail "state line for HEADLESS-2 is not size=960x540: $(grep 'HEADLESS-2 state' "$workdir/compositor.log")"
"$swcmsg" list-outputs > "$workdir/list.out" || fail "swcmsg list-outputs failed"
grep -q '"name":"HEADLESS-2".*"width":960,"height":540' "$workdir/list.out" \
    || fail "swcmsg list-outputs does not report HEADLESS-2 at 960x540: $(cat "$workdir/list.out")"
size=$(sed -n 2p "$workdir/HEADLESS-2.ppm")
[[ "$size" == "1920 1080" ]] || fail "grim -o HEADLESS-2 is $size, not 1920 1080 (physical pixels)"
echo "output-content-test: scale 2.0 — $(grep 'HEADLESS-2 state' "$workdir/compositor.log"); grim -o HEADLESS-2 ${size/ /x}"
stop_session

# ── Case 7: HEADLESS-2 mirrors HEADLESS-1, no workspace of its own ──
cat > "$workdir/config.json" <<'JSON'
{"outputs":{"HEADLESS-2":{"mirror":"HEADLESS-1"}}}
JSON
new_runtime_dir
echo "output-content-test: starting compositor (headless, pixman, 2 virtual outputs, SWC_CONFIG=$workdir/config.json)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=2 WLR_RENDERER=pixman WLR_LOG=error \
    SWC_CONFIG="$workdir/config.json" \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"
[[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created the IPC socket"

grep -q '^\[compositor\] output HEADLESS-2 mirrors HEADLESS-1 at 0,0; no workspaces$' "$workdir/compositor.log" \
    || fail "HEADLESS-2 not logged as mirroring HEADLESS-1 at 0,0"

# No focus-output call: HEADLESS-2 has no workspace, so HEADLESS-1 (the only
# output the core knows about) is already the focused one and gets the client.
: > "$workdir/client.out"
"$workdir/solid-client" > "$workdir/client.out" 2> "$workdir/client.err" &
client_pid=$!
for _ in $(seq 1 40); do
    grep -q '^MAPPED' "$workdir/client.out" && break
    sleep 0.25
done
grep -q '^MAPPED' "$workdir/client.out" || fail "client never mapped: $(cat "$workdir/client.err")"
echo "output-content-test: mirror client $(cat "$workdir/client.out")"
sleep 1 # let both outputs render a frame with the client in it

grim -t ppm -o HEADLESS-1 "$workdir/mirror1.ppm" || fail "grim -o HEADLESS-1 failed"
grim -t ppm -o HEADLESS-2 "$workdir/mirror2.ppm" || fail "grim -o HEADLESS-2 failed"
cmp -s "$workdir/mirror1.ppm" "$workdir/mirror2.ppm" \
    || fail "grim -o HEADLESS-1 and grim -o HEADLESS-2 are not byte-identical"

"$swcmsg" list-outputs > "$workdir/mirror-list.out" || fail "swcmsg list-outputs failed"
names=$(grep -o '"name":"[^"]*"' "$workdir/mirror-list.out")
count=$(wc -l <<<"$names")
[[ "$count" -eq 1 ]] || fail "swcmsg list-outputs reports $count outputs, not 1: $(cat "$workdir/mirror-list.out")"
grep -q '"name":"HEADLESS-1"' <<<"$names" || fail "swcmsg list-outputs does not report HEADLESS-1: $(cat "$workdir/mirror-list.out")"
echo "output-content-test: mirror — HEADLESS-2 mirrors HEADLESS-1, grim -o images byte-identical, 1 output listed ($names)"
stop_session

echo "output-content-test: PASS — each output shows its own layout region, configured position and transform applied"
