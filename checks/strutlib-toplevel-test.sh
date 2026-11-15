#!/usr/bin/env bash
# Headless check of strutlib's xdg-toplevel surface.
#
# One headless output (1920x1080, pixman). `strut --toplevel-demo` maps a
# `strutlib.Surface.Toplevel` with app id `strutlib-demo` and fills its
# buffer with 2e 8b 57 (plus one pixfont line):
#
#   1. map     — `swcmsg list-windows` shows appId strutlib-demo with a
#                non-zero geometry; grim has > 0 px of the fill colour.
#   2. resize  — a second window (checks/solid-client.c, magenta) retiles the
#                output: the demo's geometry changes, it acks the configure,
#                reallocates both buffers and repaints, so a second grim has
#                fewer fill pixels (and still > 0). `layout set-master-ratio`
#                then moves the split again: a third, different count.
#   3. close   — solid-client killed, the demo focused again, `swcmsg
#                close-focused` → xdg_toplevel.close → the demo exits 0
#                within 2 s, reaped (no <defunct>).
#   4. SIGTERM — a second demo (`--app-id strutlib-demo-term`) maps, then
#                `kill -TERM` → exit 0 within 2 s.
#
# Neither demo's stderr may carry a Wayland protocol error.
#
# No VM and no GPU: headless backend + pixman renderer, ~10 s. Run from the
# repo root inside `nix develop` (or via `make strutlib-toplevel-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$strut" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "strutlib-toplevel-test: $b missing — run 'make build' first" >&2; exit 1; }
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
demo_pid=""
solid_pid=""
term_pid=""

cleanup() {
    for p in "$term_pid" "$solid_pid" "$demo_pid" "$compositor_pid"; do
        [[ -n "$p" ]] && kill "$p" 2>/dev/null || true
        [[ -n "$p" ]] && wait "$p" 2>/dev/null || true
    done
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "strutlib-toplevel-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    for f in demo.err term.err; do
        [[ -f "$workdir/$f" ]] && { echo "--- $f ---" >&2; tail -30 "$workdir/$f" >&2; }
    done
    exit 1
}

# Count the pixels of one colour ($2 = "rr gg bb") in a PPM file.
colour_in() {
    local ppm="$1" rgb="$2" header
    header=$(head -n 3 "$ppm" | wc -c) # "P6\n<w> <h>\n255\n"
    tail -c +"$((header + 1))" "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $rgb\$" || true
}

fill_px() {
    grim -t ppm -o HEADLESS-1 "$workdir/shot.ppm" || fail "grim -o HEADLESS-1 failed"
    colour_in "$workdir/shot.ppm" "$fill_rgb"
}

# The demo's `"geometry":{...}` object from list-windows ($1 = app id).
geometry_of() {
    "$swcmsg" list-windows | tr '}' '\n' | grep -F "\"appId\":\"$1\"" | head -1 \
        | grep -oE '"geometry":\{"x":-?[0-9]+,"y":-?[0-9]+,"width":[0-9]+,"height":[0-9]+' || true
}

# The window id of app id $1 in list-windows.
window_id_of() {
    "$swcmsg" list-windows | tr '}' '\n' | grep -F "\"appId\":\"$1\"" | head -1 \
        | grep -oE '"id":[0-9]+' | head -1 | grep -oE '[0-9]+' || true
}

# Wait until the fill count differs from $1 and is stable for two shots; print it.
fill_changed_from() {
    local prev="$1" last=-1 n
    for _ in $(seq 1 40); do
        n=$(fill_px)
        [[ "$n" -ne "$prev" && "$n" -eq "$last" ]] && { echo "$n"; return 0; }
        last=$n
        sleep 0.1
    done
    echo "$last"
}

# Exit status of pid $1 within $2 s into $exit_status, or fail; asserts no <defunct>.
# Not called in $(...): a subshell cannot wait for the parent's children.
exit_within() {
    local pid="$1" secs="$2" what="$3"
    exit_status=0
    for _ in $(seq 1 $((secs * 10))); do
        kill -0 "$pid" 2>/dev/null || break
        if [[ "$(ps -o stat= -p "$pid" 2>/dev/null)" == Z* ]]; then break; fi
        sleep 0.1
    done
    if kill -0 "$pid" 2>/dev/null && [[ "$(ps -o stat= -p "$pid" 2>/dev/null)" != Z* ]]; then
        fail "$what: still running after ${secs} s"
    fi
    wait "$pid" || exit_status=$?
    ps -o stat= -p "$pid" 2>/dev/null | grep -q Z && fail "$what: <defunct> after wait"
    return 0
}

no_protocol_error() {
    grep -qiE "protocol error|error [0-9]+:|wl_display.*error" "$workdir/$1" \
        && fail "Wayland protocol error in $1: $(grep -iE 'protocol error|error [0-9]+:' "$workdir/$1" | head -3)"
    return 0
}

fill_rgb="2e 8b 57"

echo "strutlib-toplevel-test: building solid-client"
cc -o "$workdir/solid-client" checks/solid-client.c \
    strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
    -Istrutlib/resources/scala-native/protocols $(pkg-config --cflags --libs wayland-client)

echo "strutlib-toplevel-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"
[[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created the IPC socket"

export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config"

before=$(fill_px)
[[ "$before" -eq 0 ]] || fail "fill colour on screen before the demo started: $before px"

# ── 1. map ──
"$strut" --toplevel-demo > "$workdir/demo.out" 2> "$workdir/demo.err" &
demo_pid=$!

geom1=""
for _ in $(seq 1 40); do
    geom1=$(geometry_of strutlib-demo)
    [[ -n "$geom1" ]] && break
    kill -0 "$demo_pid" 2>/dev/null || fail "the demo exited before mapping"
    sleep 0.1
done
[[ -n "$geom1" ]] || fail "list-windows never showed appId strutlib-demo: $("$swcmsg" list-windows)"
w1=$(grep -oE '"width":[0-9]+' <<<"$geom1" | grep -oE '[0-9]+')
h1=$(grep -oE '"height":[0-9]+' <<<"$geom1" | grep -oE '[0-9]+')
[[ "$w1" -gt 0 && "$h1" -gt 0 ]] || fail "strutlib-demo geometry is empty: $geom1"
px1=$(fill_changed_from 0)
[[ "$px1" -gt 0 ]] || fail "no fill-colour ($fill_rgb) pixel on HEADLESS-1 with the demo mapped"
echo "strutlib-toplevel-test: mapped — $geom1, fill px $px1"

# ── 2. resize ──
"$workdir/solid-client" > "$workdir/solid.out" 2> "$workdir/solid.err" &
solid_pid=$!
geom2="$geom1"
for _ in $(seq 1 40); do
    geom2=$(geometry_of strutlib-demo)
    [[ "$geom2" != "$geom1" ]] && break
    sleep 0.1
done
[[ "$geom2" != "$geom1" ]] || fail "a second window did not change the demo's geometry ($geom1)"
px2=$(fill_changed_from "$px1")
[[ "$px2" -gt 0 && "$px2" -lt "$px1" ]] \
    || fail "after the retile: fill px $px2, want 0 < n < $px1 (the buffer was not resized/repainted)"
echo "strutlib-toplevel-test: retiled — $geom2, fill px $px2"

"$swcmsg" layout set-master-ratio 0.7 > /dev/null || fail "swcmsg layout set-master-ratio 0.7 failed"
geom3="$geom2"
for _ in $(seq 1 40); do
    geom3=$(geometry_of strutlib-demo)
    [[ "$geom3" != "$geom2" ]] && break
    sleep 0.1
done
[[ "$geom3" != "$geom2" ]] || fail "set-master-ratio 0.7 did not change the demo's geometry ($geom2)"
px3=$(fill_changed_from "$px2")
[[ "$px3" -gt 0 && "$px3" -ne "$px2" ]] || fail "after set-master-ratio: fill px $px3, want > 0 and != $px2"
echo "strutlib-toplevel-test: master ratio 0.7 — $geom3, fill px $px3"
resizes=$(grep -c '^\[strut\] toplevel [0-9]*x[0-9]* scale' "$workdir/demo.err" || true)
[[ "$resizes" -ge 3 ]] || fail "the demo logged $resizes repaints, want >= 3 (map, retile, ratio)"

# ── 3. close-focused ──
kill "$solid_pid"; wait "$solid_pid" 2>/dev/null || true; solid_pid=""
demo_id=$(window_id_of strutlib-demo)
[[ -n "$demo_id" ]] || fail "no window id for strutlib-demo: $("$swcmsg" list-windows)"
for _ in $(seq 1 40); do
    "$swcmsg" get-focused | grep -qF "\"id\":$demo_id," && break
    sleep 0.1
done
"$swcmsg" get-focused | grep -qF "\"id\":$demo_id," \
    || fail "the demo (id $demo_id) is not focused after solid-client left: $("$swcmsg" get-focused)"
"$swcmsg" close-focused > /dev/null || fail "swcmsg close-focused failed"
exit_within "$demo_pid" 2 "close-focused"
demo_pid=""
[[ "$exit_status" -eq 0 ]] || fail "the demo exited $exit_status after close-focused, want 0"
no_protocol_error demo.err
echo "strutlib-toplevel-test: close-focused — exit 0"

# ── 4. SIGTERM ──
"$strut" --toplevel-demo --app-id strutlib-demo-term > "$workdir/term.out" 2> "$workdir/term.err" &
term_pid=$!
for _ in $(seq 1 40); do
    [[ -n "$(geometry_of strutlib-demo-term)" ]] && break
    kill -0 "$term_pid" 2>/dev/null || fail "the --app-id demo exited before mapping"
    sleep 0.1
done
[[ -n "$(geometry_of strutlib-demo-term)" ]] || fail "list-windows never showed appId strutlib-demo-term"
kill -TERM "$term_pid"
exit_within "$term_pid" 2 "SIGTERM"
term_pid=""
[[ "$exit_status" -eq 0 ]] || fail "the demo exited $exit_status after SIGTERM, want 0"
no_protocol_error term.err
echo "strutlib-toplevel-test: SIGTERM — exit 0"

echo "strutlib-toplevel-test: PASS — appId strutlib-demo mapped (fill px $px1), retile $px1 → $px2 → $px3 px, close-focused and SIGTERM exit 0, no protocol error"
