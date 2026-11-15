#!/usr/bin/env bash
# Headless check of strut's click targets, the workspace click
# and the thermal detail popup.
#
# Headless has no pointer device (see strut-seat-test.sh), so the clicks are
# `strut --click <target>`: one synthetic enter/press/release/leave per tick
# at the target's centre, queued in the C shim exactly where the wl_pointer
# listeners queue theirs and folded through the same pure PanelPointer — so
# hit-testing, hover and the actions are the real path; only the source of
# the events is synthetic.
#
#   1. A solid client maps on workspace 1; `swcmsg switch-workspace 2` →
#      the indicator shows " 1 [2]". `--click workspace:1` → strut logs
#      "switch-workspace 1: ok" and swc's get-status says workspace 1.
#   2. `--click thermal` → swc logs the "strut-detail" layer surface, strut
#      logs "detail: thermal open, N lines" with N = the host's thermal
#      zones (temperature-widget R3: every zone), and grim sees the popup's
#      DetailPopup.Border (f5 c2 e7) px; none before.
#   3. `--click thermal` again closes it (toggle) — 0 border px; reopened,
#      `--click detail` (a click on the popup) closes it too.
#   4. Each synthetic enter hovers its target: the hover repaint logged under
#      --log-pointer is narrower than the panel — only that widget's region.
#
# `--click clock` (no action) spaces the clicks a tick apart so each grim
# lands between them. No VM, no GPU: headless + pixman, ~15s. Run from the
# repo root inside `nix develop` (or via `make strut-click-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$strut" "$swcmsg"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-click-test: $b missing — run 'make build' first" >&2
        exit 1
    fi
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
client_pid=""
strut_pid=""

cleanup() {
    for p in "$strut_pid" "$client_pid" "$compositor_pid"; do
        [[ -n "$p" ]] && kill "$p" 2>/dev/null || true
        [[ -n "$p" ]] && wait "$p" 2>/dev/null || true
    done
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "strut-click-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    [[ -f "$workdir/strut.err" ]] && { echo "--- strut log ---" >&2; tail -40 "$workdir/strut.err" >&2; }
    exit 1
}

wait_log() {
    local file="$1" text="$2" n="${3:-1}"
    for _ in $(seq 1 60); do
        [[ "$(grep -cF -- "$text" "$file" || true)" -ge "$n" ]] && return 0
        sleep 0.1
    done
    fail "never saw '$text' (x$n) in $(basename "$file")"
}

border_rgb="f5 c2 e7"
border_px() {
    grim -t ppm -o HEADLESS-1 "$workdir/shot.ppm" || fail "grim -o HEADLESS-1 failed"
    local header
    header=$(head -n 3 "$workdir/shot.ppm" | wc -c)
    tail -c +"$((header + 1))" "$workdir/shot.ppm" | od -An -v -tx1 -w3 | grep -c "^ $border_rgb\$" || true
}

active_ws() {
    "$swcmsg" get-status | grep -o '"activeWorkspace":[0-9]*' | head -1 | cut -d: -f2
}

zones=$(find /sys/class/thermal -maxdepth 1 -name 'thermal_zone*' 2>/dev/null | wc -l)
want_lines=$(( zones > 0 ? zones : 1 ))

echo "strut-click-test: building the probe client"
cc -o "$workdir/solid-client" checks/solid-client.c \
    strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
    -Istrutlib/resources/scala-native/protocols $(pkg-config --cflags --libs wayland-client)

echo "strut-click-test: starting compositor (headless, pixman, 1 virtual output)"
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

"$workdir/solid-client" > "$workdir/client.out" 2> "$workdir/client.err" &
client_pid=$!
for _ in $(seq 1 40); do
    grep -q '^MAPPED' "$workdir/client.out" && break
    sleep 0.25
done
grep -q '^MAPPED' "$workdir/client.out" || fail "client never mapped: $(cat "$workdir/client.err")"

"$swcmsg" switch-workspace 2 > /dev/null || fail "swcmsg switch-workspace 2 failed"
[[ "$(active_ws)" == "2" ]] || fail "not on workspace 2 before the click: $("$swcmsg" get-status)"

before=$(border_px)
[[ "$before" -eq 0 ]] || fail "popup border colour on screen before strut: $before px"

echo "strut-click-test: starting strut with 8 synthetic clicks ($zones thermal zones on this host)"
"$strut" --log-pointer \
    --click workspace:1 --click thermal --click clock --click thermal \
    --click clock --click thermal --click clock --click detail \
    > /dev/null 2> "$workdir/strut.err" &
strut_pid=$!

# 1. workspace click
wait_log "$workdir/strut.err" "[strut] click: workspace:1 -> switch-workspace 1: ok"
ws=$(active_ws)
[[ "$ws" == "1" ]] || fail "swc is on workspace '$ws' after the workspace:1 click"
echo "strut-click-test: workspace:1 click — swc on workspace $ws"

# 2. thermal opens the popup with every zone
wait_log "$workdir/strut.err" "[strut] detail: thermal open, $want_lines lines"
wait_log "$workdir/compositor.log" "[layer-shell] new surface: strut-detail"
open1=0
for _ in $(seq 1 10); do
    open1=$(border_px)
    [[ "$open1" -gt 0 ]] && break
    sleep 0.05
done
[[ "$open1" -gt 0 ]] || fail "popup open but no border ($border_rgb) px on HEADLESS-1"
echo "strut-click-test: thermal click — popup open, $want_lines lines, $open1 border px"

# 3. thermal again closes, a third opens, a click on the popup closes
wait_log "$workdir/strut.err" "[strut] detail: closed" 1
wait_log "$workdir/compositor.log" "[layer-shell] surface destroyed: strut-detail" 1
closed1=$(border_px)
[[ "$closed1" -eq 0 ]] || fail "popup toggled closed but $closed1 border px remain"
echo "strut-click-test: second thermal click — closed, 0 border px"

wait_log "$workdir/strut.err" "[strut] detail: thermal open, $want_lines lines" 2
wait_log "$workdir/strut.err" "[strut] detail: closed" 2
wait_log "$workdir/compositor.log" "[layer-shell] surface destroyed: strut-detail" 2
closed2=$(border_px)
[[ "$closed2" -eq 0 ]] || fail "popup closed by a click on it but $closed2 border px remain"
echo "strut-click-test: click on the popup — closed, 0 border px"

# 4. hover repaints only the hovered widget's region
grep -E '^\[strut\] hover: thermal repaint [0-9]+,[0-9]+ [0-9]+x[0-9]+$' "$workdir/strut.err" > "$workdir/hover" \
    || fail "no hover repaint logged for the thermal target"
panel_w=$(grep -oE '^\[strut\] top panel [0-9]+x' "$workdir/strut.err" | grep -oE '[0-9]+')
hover_w=$(head -1 "$workdir/hover" | grep -oE '[0-9]+x[0-9]+$' | cut -dx -f1)
[[ "$hover_w" -gt 0 && "$hover_w" -lt "$panel_w" ]] \
    || fail "hover repaint ${hover_w}px wide, not narrower than the ${panel_w}px panel"
echo "strut-click-test: hover — repainted ${hover_w}px of the ${panel_w}px panel"

grep -qF "is not on the panel, dropped" "$workdir/strut.err" && fail "a --click target was dropped"
kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"

echo "strut-click-test: PASS — workspace:1 click switched swc 2 → 1; thermal popup opened ($want_lines lines, $open1 border px), toggled closed, closed by a click on it; hover repainted ${hover_w}/${panel_w}px"
