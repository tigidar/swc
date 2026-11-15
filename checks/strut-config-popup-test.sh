#!/usr/bin/env bash
# Headless check of strut's configuration popup — a second
# overlay layer surface opened from the gear slot, edited from the keyboard,
# applied live and persisted to the `strut` section of
# $XDG_CONFIG_HOME/swc/overrides.json, over the declared
# defaults of a `$SWC_CONFIG` system file.
#
# Headless has no keyboard or pointer device (strut-seat-test.sh), so the
# input is `strut --click gear` plus `--key <name>` / `--type <text>`: one
# step per tick, queued in the C shim exactly where the wl_pointer and
# wl_keyboard listeners queue theirs and folded through the same pure
# ConfigPopup — only the source of the events is synthetic. No swcmsg: the
# popup is strut's own surface.
#
#   1. `--click gear` → swc logs the "strut-config" layer surface, strut logs
#      "config: open, 12 rows, layer shell v4", and grim sees the popup's
#      ConfigPopup.Border (94 e2 d5) px; none before strut.
#   2. `--key escape` closes it — "config: closed", the surface destroyed,
#      0 border px.
#   3. Reopened: Return on `edge` (top → bottom); Down, Return, two
#      Backspaces, `--type 40`, Return on `thickness`; six Downs and Return
#      on `apply` → "config: apply, saved <path>", the panel re-created as
#      "bottom panel <W>x40, exclusive zone 40", the popup closed, and the
#      overrides file's `strut` says edge bottom / thickness 40 with its
#      `widgets` key kept, swc's own `terminal` key kept, and no
#      `grace_ms` (the system file's value: Apply writes only what differs);
#      grim sees the accent stripe (89 b4 fa) on the bottom panel's top rows.
#   4. The overrides file rewritten to edge left, `kill -USR2` → "config: reloaded,
#      applying" and "left panel 32x<H>".
#
# No VM, no GPU: headless + pixman, ~30s. Run from the repo root inside
# `nix develop` (or via `make strut-config-popup-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-config-popup-test: $b missing — run 'make build' first" >&2
        exit 1
    fi
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
strut_pid=""

cleanup() {
    for p in "$strut_pid" "$compositor_pid"; do
        [[ -n "$p" ]] && kill "$p" 2>/dev/null || true
        [[ -n "$p" ]] && wait "$p" 2>/dev/null || true
    done
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "strut-config-popup-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    [[ -f "$workdir/strut.err" ]] && { echo "--- strut log ---" >&2; tail -40 "$workdir/strut.err" >&2; }
    [[ -f "$config" ]] && { echo "--- overrides.json ---" >&2; cat "$config" >&2; echo >&2; }
    exit 1
}

wait_log() {
    local file="$1" text="$2" n="${3:-1}"
    for _ in $(seq 1 300); do
        [[ "$(grep -cF -- "$text" "$file" || true)" -ge "$n" ]] && return 0
        sleep 0.1
    done
    fail "never saw '$text' (x$n) in $(basename "$file")"
}

shot() {
    grim -t ppm -o HEADLESS-1 "$workdir/shot.ppm" || fail "grim -o HEADLESS-1 failed"
}

# Pixels of colour $1 ("rr gg bb") in the last shot, optionally only rows $2..$3.
count_px() {
    local rgb="$1" from="${2:-0}" to="${3:-100000}"
    local header w
    header=$(head -n 3 "$workdir/shot.ppm" | wc -c)
    w=$(sed -n 2p "$workdir/shot.ppm" | cut -d' ' -f1)
    tail -c +"$((header + 1))" "$workdir/shot.ppm" | od -An -v -tx1 -w3 \
        | awk -v w="$w" -v from="$from" -v to="$to" -v rgb=" $rgb" \
            'BEGIN { n = 0 } { y = int((NR - 1) / w); if (y >= from && y <= to && $0 == rgb) n++ } END { print n }'
}

border_rgb="94 e2 d5"
accent_rgb="89 b4 fa"

echo "strut-config-popup-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!
for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created its Wayland socket"

mkdir -p "$workdir/config/swc"
config="$workdir/config/swc/overrides.json"
echo '{"terminal": "foot", "strut": {"widgets": [{"kind": "clock"}], "thickness": 32}}' > "$config"
echo '{"strut": {"grace_ms": 500}}' > "$workdir/system.json"
unset SWC_OVERRIDES
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config" \
    SWC_CONFIG="$workdir/system.json"

shot
before=$(count_px "$border_rgb")
[[ "$before" -eq 0 ]] || fail "config popup border colour on screen before strut: $before px"
out_h=$(sed -n 2p "$workdir/shot.ppm" | cut -d' ' -f2)

echo "strut-config-popup-test: starting strut with the scripted popup session"
"$strut" --no-status \
    --click gear --click clock --key escape \
    --click gear --key return \
    --key down --key return --key backspace --key backspace --type 40 --key return \
    --key down --key down --key down --key down --key down --key down --key return \
    > /dev/null 2> "$workdir/strut.err" &
strut_pid=$!

# 1. the gear opens the popup
wait_log "$workdir/strut.err" "[strut] config: open, 12 rows, layer shell v4"
wait_log "$workdir/compositor.log" "[layer-shell] new surface: strut-config"
open1=0
for _ in $(seq 1 10); do
    shot
    open1=$(count_px "$border_rgb")
    [[ "$open1" -gt 0 ]] && break
    sleep 0.05
done
[[ "$open1" -gt 0 ]] || fail "popup open but no border ($border_rgb) px on HEADLESS-1"
echo "strut-config-popup-test: gear click — popup open, $open1 border px"

# 2. Escape closes it
wait_log "$workdir/strut.err" "[strut] config: closed" 1
wait_log "$workdir/compositor.log" "[layer-shell] surface destroyed: strut-config" 1
shot
closed1=$(count_px "$border_rgb")
[[ "$closed1" -eq 0 ]] || fail "Escape closed the popup but $closed1 border px remain"
echo "strut-config-popup-test: Escape — closed, 0 border px"

# 3. edit edge + thickness, apply
wait_log "$workdir/strut.err" "[strut] config: open, 12 rows" 2
wait_log "$workdir/strut.err" "[strut] config: apply, saved $config"
wait_log "$workdir/strut.err" "exclusive zone 40"
panel_line=$(grep -E '^\[strut\] bottom panel [0-9]+x40, exclusive zone 40$' "$workdir/strut.err" | tail -1)
[[ -n "$panel_line" ]] || fail "no 'bottom panel <W>x40, exclusive zone 40' after apply"
wait_log "$workdir/strut.err" "[strut] config: closed" 2
grep -q '"edge":"bottom"' "$config" || fail "overrides.json does not say edge bottom"
grep -q '"thickness":40' "$config" || fail "overrides.json does not say thickness 40"
grep -q '"kind":"clock"' "$config" || fail "overrides.json lost its widgets key"
grep -q '"terminal":"foot"' "$config" || fail "overrides.json lost swc's terminal key"
grep -q '"grace_ms"' "$config" && fail "overrides.json repeats the declared grace_ms (Apply must be sparse)"
[[ ! -e "$config.strut.tmp" ]] || fail "the atomic write left $config.strut.tmp behind"
stripe=0
for _ in $(seq 1 10); do
    shot
    stripe=$(count_px "$accent_rgb" "$((out_h - 40))" "$((out_h - 39))")
    [[ "$stripe" -gt 0 ]] && break
    sleep 0.1
done
[[ "$stripe" -gt 0 ]] || fail "no accent stripe ($accent_rgb) on rows $((out_h - 40))..$((out_h - 39)) after the edge change"
[[ "$(count_px "$border_rgb")" -eq 0 ]] || fail "popup border px remain after apply"
echo "strut-config-popup-test: apply — ${panel_line#\[strut\] }, saved, $stripe stripe px at the bottom"

# 4. SIGUSR2 re-reads the file
echo '{"terminal": "foot", "strut": {"edge": "left", "thickness": 32}}' > "$config"
kill -USR2 "$strut_pid"
wait_log "$workdir/strut.err" "[strut] config: reloaded, applying"
wait_log "$workdir/strut.err" "[strut] left panel 32x$out_h, exclusive zone 32"
echo "strut-config-popup-test: SIGUSR2 — reloaded, left panel 32x$out_h"

grep -qF "dropped" "$workdir/strut.err" && fail "a scripted step was dropped"
kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"

echo "strut-config-popup-test: PASS — gear opened the popup ($open1 border px), Escape closed it, keyboard edit + apply moved the panel to the bottom at 40 px (strut section of overrides.json saved atomically and sparse, widgets and swc keys kept), SIGUSR2 re-read moved it left"
