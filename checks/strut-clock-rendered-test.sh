#!/usr/bin/env bash
# Headless check that strut's panel reaches the screen (backlog
# entry strut-clock-rendered).
#
# One headless output (1920x1080, pixman). `grim -o HEADLESS-1` before strut
# starts has no pixel of the clock colour (cd d6 f4, Clock.Fg) and none of
# the accent (89 b4 fa, PanelView.Accent). With strut's default top panel
# (1920x32) mapped, the clock text puts > 0 pixels of cd d6 f4 on the output
# and the accent line along the inner edge is exactly 2 x 1920 pixels. The
# clock count depends on the glyphs of the current time, so only > 0 is
# asserted; the accent count is fixed by the panel geometry.
#
# No VM and no GPU: headless backend + pixman renderer, ~5s. Run from the
# repo root inside `nix develop` (or via `make strut-clock-rendered-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-clock-rendered-test: $b missing — run 'make build' first" >&2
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
    echo "strut-clock-rendered-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    [[ -f "$workdir/strut.err" ]] && { echo "--- strut stderr ---" >&2; tail -30 "$workdir/strut.err" >&2; }
    exit 1
}

# Count the pixels of one colour ($2 = "rr gg bb") in a PPM file.
colour_in() {
    local ppm="$1" rgb="$2" header
    header=$(head -n 3 "$ppm" | wc -c) # "P6\n<w> <h>\n255\n"
    tail -c +"$((header + 1))" "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $rgb\$" || true
}

shot() {
    grim -t ppm -o HEADLESS-1 "$workdir/$1.ppm" || fail "grim -o HEADLESS-1 failed"
    echo "$workdir/$1.ppm"
}

clock_rgb="cd d6 f4"
accent_rgb="89 b4 fa"

echo "strut-clock-rendered-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"

# An empty config dir: strut's defaults (top panel, 32 px, %H:%M), not the host's config.
mkdir -p "$workdir/config"
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config"

before=$(shot before)
clock_before=$(colour_in "$before" "$clock_rgb")
accent_before=$(colour_in "$before" "$accent_rgb")
echo "strut-clock-rendered-test: before strut — clock-colour px $clock_before, accent px $accent_before"
[[ "$clock_before" -eq 0 ]] || fail "clock colour on screen before strut started: $clock_before px"
[[ "$accent_before" -eq 0 ]] || fail "accent colour on screen before strut started: $accent_before px"

"$strut" > "$workdir/strut.out" 2> "$workdir/strut.err" &
strut_pid=$!

for _ in $(seq 1 40); do
    grep -qF "[strut] top panel 1920x32" "$workdir/strut.err" && break
    sleep 0.25
done
grep -qF "[strut] top panel 1920x32" "$workdir/strut.err" \
    || fail "strut never logged '[strut] top panel 1920x32'"

# The first frame may land a moment after the configure; poll the screenshot.
clock_px=0
accent_px=0
for _ in $(seq 1 20); do
    after=$(shot after)
    clock_px=$(colour_in "$after" "$clock_rgb")
    accent_px=$(colour_in "$after" "$accent_rgb")
    [[ "$clock_px" -gt 0 && "$accent_px" -eq 3840 ]] && break
    sleep 0.25
done
echo "strut-clock-rendered-test: with strut — clock-colour px $clock_px, accent px $accent_px"
[[ "$clock_px" -gt 0 ]] || fail "no clock-colour ($clock_rgb) pixel on HEADLESS-1 with strut running"
[[ "$accent_px" -eq 3840 ]] || fail "expected 3840 accent ($accent_rgb) px (2 x 1920), saw $accent_px"

kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"
echo "strut-clock-rendered-test: PASS — clock drawn ($clock_px px of $clock_rgb), accent line 2 x 1920 px, 0 of either before strut"
