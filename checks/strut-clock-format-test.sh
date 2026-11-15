#!/usr/bin/env bash
# Headless check that strut's `clock_format` reaches the screen
# (backlog entry strut-clock-format).
#
# One headless output (1920x1080, pixman), strut's default top panel
# (1920x32), the clock last at the end of the bar (Spleen 16x32, so a
# `%H:%M:%S` clock is the rightmost 8 x 16 = 128 px, `%H:%M` the rightmost
# 80 px). Only the clock slot is compared: the cpu widget's percentage
# repaints the rest of the bar every tick.
#
#   1. `{"clock_format":"%H:%M:%S"}` — two `grim -o HEADLESS-1` shots 2 s
#      apart differ inside the 128 px slot (the seconds repaint).
#   2. strut defaults (`%H:%M`) — two shots 2 s apart inside one minute are
#      byte-identical inside the 80 px slot (redraw only on change).
#   3. `{"clock_format":"%Q"}` — exactly one `[strut] config: clock_format`
#      warning on stderr, and the panel is still drawn (clock-colour px in
#      the slot, the 2 x 1920 px accent line).
#
# No VM and no GPU: headless backend + pixman renderer, ~15 s. Run from the
# repo root inside `nix develop` (or via `make strut-clock-format-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-clock-format-test: $b missing — run 'make build' first" >&2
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
    echo "strut-clock-format-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    [[ -f "$workdir/strut.err" ]] && { echo "--- strut stderr ---" >&2; tail -30 "$workdir/strut.err" >&2; }
    exit 1
}

width=1920
thickness=32
clock_rgb="cd d6 f4"
accent_rgb="89 b4 fa"

# One "rr gg bb" line per pixel of the PPM file $1.
pixels() {
    local header
    header=$(head -n 3 "$1" | wc -c) # "P6\n<w> <h>\n255\n"
    tail -c +"$((header + 1))" "$1" | od -An -v -tx1 -w3
}

# The rightmost $2 px of the panel's rows (the clock slot), one pixel per line.
# dd reads only the panel's rows, so no reader quits early (SIGPIPE under pipefail).
clock_slot() {
    local header
    header=$(head -n 3 "$1" | wc -c)
    dd if="$1" iflag=skip_bytes,count_bytes skip="$header" count=$((width * thickness * 3)) status=none \
        | od -An -v -tx1 -w3 | awk -v w="$width" -v n="$2" '(NR - 1) % w >= w - n'
}

colour_count() { grep -c "^ $2\$" "$1" || true; }

shot() {
    grim -t ppm -o HEADLESS-1 "$workdir/$1.ppm" || fail "grim -o HEADLESS-1 failed"
    echo "$workdir/$1.ppm"
}

# Start strut with config $1 (JSON, or "" for no file) and wait for its panel.
start_strut() {
    rm -rf "$workdir/config"
    mkdir -p "$workdir/config/strut"
    [[ -n "$1" ]] && printf '%s\n' "$1" > "$workdir/config/strut/config.json"
    XDG_CONFIG_HOME="$workdir/config" "$strut" > "$workdir/strut.out" 2> "$workdir/strut.err" &
    strut_pid=$!
    for _ in $(seq 1 40); do
        grep -qF "[strut] top panel ${width}x${thickness}" "$workdir/strut.err" && break
        sleep 0.25
    done
    grep -qF "[strut] top panel ${width}x${thickness}" "$workdir/strut.err" \
        || fail "strut never logged '[strut] top panel ${width}x${thickness}' (config: ${1:-none})"
    # The first frame may land a moment after the configure.
    for _ in $(seq 1 20); do
        clock_slot "$(shot first)" "$2" > "$workdir/first.slot"
        [[ "$(colour_count "$workdir/first.slot" "$clock_rgb")" -gt 0 ]] && return 0
        sleep 0.25
    done
    fail "no clock-colour ($clock_rgb) px in the rightmost $2 px with config ${1:-none}"
}

echo "strut-clock-format-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0

# ── 1. %H:%M:%S repaints every second ────────────────────────────────
seconds_fmt='%H:%M:%S'
start_strut "{\"clock_format\":\"$seconds_fmt\"}" 128
clock_slot "$(shot s1)" 128 > "$workdir/s1.slot"
sleep 2
clock_slot "$(shot s2)" 128 > "$workdir/s2.slot"
s_px=$(colour_count "$workdir/s2.slot" "$clock_rgb")
s_diff=$(diff "$workdir/s1.slot" "$workdir/s2.slot" | grep -c '^>' || true)
echo "strut-clock-format-test: $seconds_fmt — clock-slot px $s_px, $s_diff of 4096 slot px changed in 2 s"
[[ "$s_diff" -gt 0 ]] || fail "$seconds_fmt: the 128 px clock slot did not change in 2 s"
stop_strut

# ── 2. the default %H:%M is identical inside one minute ──────────────
# Keep both shots inside one minute: past :54 wait for the next one.
sec=$((10#$(date +%S)))
[[ "$sec" -le 54 ]] || sleep $((61 - sec))
start_strut "" 80
minute_before=$(date +%H%M)
clock_slot "$(shot m1)" 80 > "$workdir/m1.slot"
sleep 2
clock_slot "$(shot m2)" 80 > "$workdir/m2.slot"
minute_after=$(date +%H%M)
[[ "$minute_before" == "$minute_after" ]] || fail "the minute rolled over between the %H:%M shots (re-run)"
m_px=$(colour_count "$workdir/m2.slot" "$clock_rgb")
echo "strut-clock-format-test: %H:%M (default) — clock-slot px $m_px, slot identical over 2 s: $(cmp -s "$workdir/m1.slot" "$workdir/m2.slot" && echo yes || echo no)"
cmp -s "$workdir/m1.slot" "$workdir/m2.slot" || fail "%H:%M: the 80 px clock slot changed inside one minute"
stop_strut

# ── 3. a bad format warns once and still draws ───────────────────────
start_strut '{"clock_format":"%Q"}' 80
warn_lines=$(grep -c '^\[strut\] config: .*clock_format' "$workdir/strut.err" || true)
accent_px=0
for _ in $(seq 1 20); do
    accent_px=$(pixels "$(shot q)" | grep -c "^ $accent_rgb\$" || true)
    [[ "$accent_px" -eq $((2 * width)) ]] && break
    sleep 0.25
done
q_px=$(colour_count "$workdir/first.slot" "$clock_rgb")
echo "strut-clock-format-test: %Q — $warn_lines clock_format warning line(s), clock-slot px $q_px, accent px $accent_px"
grep '^\[strut\] config: .*clock_format' "$workdir/strut.err" | sed 's/^/  /' || true
[[ "$warn_lines" -eq 1 ]] || fail "%Q: expected exactly 1 '[strut] config: clock_format' warning, saw $warn_lines"
[[ "$accent_px" -eq $((2 * width)) ]] || fail "%Q: expected $((2 * width)) accent px, saw $accent_px"
kill -0 "$strut_pid" 2>/dev/null || fail "%Q: strut exited"

echo "strut-clock-format-test: PASS — $seconds_fmt slot changed ($s_diff px in 2 s), %H:%M slot identical inside a minute, %Q warned once and drew the panel"
