#!/usr/bin/env bash
# Headless check of the widgets[] hot-apply: SIGUSR2 re-reads the
# config file and swaps the bar's slot list in place.
#
# One headless output (1920x1080, pixman), strut's default top panel
# (1920x32) with `--no-status` (no workspace slot), so the only clock-colour
# (cd d6 f4) text in the panel rows is whatever `widgets[]` configures.
#
#   1. `{"widgets":[{"kind":"cpu"}]}` — exactly one run, as wide as
#      `CpuFormat.compact` ("cpu N%", 6..8 x 16 px: 81..128 px) — the cpu
#      reader is still running and shows a text.
#   2. The file rewritten to `{"widgets":[{"kind":"clock"}]}`, `kill -USR2`
#      — "config: reloaded, applying", then exactly one run, at most 80 px
#      wide (the default `%H:%M` clock's 5 x 16 px cell — never as wide as
#      `cpu N%`'s 81..128 px): the cpu text is gone, replaced by the clock.
#
# No VM and no GPU: headless backend + pixman renderer, ~10 s. Run from the
# repo root inside `nix develop` (or via `make widget-config-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "widget-config-test: $b missing — run 'make build' first" >&2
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
    echo "widget-config-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    [[ -f "$workdir/strut.err" ]] && { echo "--- strut stderr ---" >&2; tail -30 "$workdir/strut.err" >&2; }
    exit 1
}

width=1920
thickness=32
clock_rgb="cd d6 f4"

shot() {
    grim -t ppm -o HEADLESS-1 "$workdir/$1.ppm" || fail "grim -o HEADLESS-1 failed"
    echo "$workdir/$1.ppm"
}

# The clock-colour pixels of the panel rows as one "<x> <y>" line each.
lit_in() {
    local header
    header=$(head -n 3 "$1" | wc -c) # "P6\n<w> <h>\n255\n"
    dd if="$1" iflag=skip_bytes,count_bytes skip="$header" count=$((width * thickness * 3)) status=none \
        | od -An -v -tx1 -w3 \
        | awk -v w="$width" -v rgb=" $clock_rgb" '$0 == rgb { print (NR - 1) % w, int((NR - 1) / w) }'
}

# "<first>-<last>" column pairs, left to right, split at gaps of >= 28 empty columns.
runs_of() {
    awk -v w="$width" '
        { lit[$1] = 1 }
        END {
            first = -1; last = -1; out = ""
            for (x = 0; x < w; x++) {
                if (!(x in lit)) continue
                if (first >= 0 && x - last - 1 >= 28) { out = out first "-" last " "; first = -1 }
                if (first < 0) first = x
                last = x
            }
            if (first >= 0) out = out first "-" last
            print out
        }' "$1"
}

run_width() {
    local first=${1%-*} last=${1#*-}
    echo $((last - first + 1))
}

echo "widget-config-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0

mkdir -p "$workdir/config/strut"
config="$workdir/config/strut/config.json"
echo '{"widgets":[{"kind":"cpu"}]}' > "$config"
export XDG_CONFIG_HOME="$workdir/config"

"$strut" --no-status > "$workdir/strut.out" 2> "$workdir/strut.err" &
strut_pid=$!

for _ in $(seq 1 40); do
    grep -qF "[strut] top panel 1920x32" "$workdir/strut.err" && break
    sleep 0.25
done
grep -qF "[strut] top panel 1920x32" "$workdir/strut.err" \
    || fail "strut never logged '[strut] top panel 1920x32'"

# ── 1. widgets:[cpu] only — one run, 'cpu N%' width ──────────────────
runs=()
for _ in $(seq 1 20); do
    lit_in "$(shot cpu)" > "$workdir/cpu.lit"
    read -r -a runs <<< "$(runs_of "$workdir/cpu.lit")"
    [[ ${#runs[@]} -eq 1 ]] && break
    sleep 0.25
done
echo "widget-config-test: widgets:[cpu] — ${#runs[@]} clock-colour run(s): ${runs[*]}"
[[ ${#runs[@]} -eq 1 ]] || fail "widgets:[cpu]: expected exactly 1 run, saw ${#runs[@]}: ${runs[*]}"
cpu_px=$(run_width "${runs[0]}")
echo "widget-config-test: cpu run ${runs[0]} ($cpu_px px; 'cpu N%' allows 81..128)"
[[ "$cpu_px" -gt 80 && "$cpu_px" -le 128 ]] \
    || fail "widgets:[cpu]: run is $cpu_px px wide; 'cpu N%' (6..8 x 16 px cells) allows 81..128"

# ── 2. rewrite to widgets:[clock], SIGUSR2 — cpu gone, clock (80 px) shown ──
echo '{"widgets":[{"kind":"clock"}]}' > "$config"
kill -USR2 "$strut_pid"

for _ in $(seq 1 40); do
    grep -qF "[strut] config: reloaded, applying" "$workdir/strut.err" && break
    sleep 0.25
done
grep -qF "[strut] config: reloaded, applying" "$workdir/strut.err" \
    || fail "strut never logged 'config: reloaded, applying' after SIGUSR2"

runs=()
for _ in $(seq 1 20); do
    lit_in "$(shot clock)" > "$workdir/clock.lit"
    read -r -a runs <<< "$(runs_of "$workdir/clock.lit")"
    [[ ${#runs[@]} -eq 1 ]] && [[ "$(run_width "${runs[0]}")" -le 80 ]] && break
    sleep 0.25
done
echo "widget-config-test: widgets:[clock] (after SIGUSR2) — ${#runs[@]} clock-colour run(s): ${runs[*]}"
[[ ${#runs[@]} -eq 1 ]] || fail "widgets:[clock]: expected exactly 1 run (no cpu text left), saw ${#runs[@]}: ${runs[*]}"
clock_px=$(run_width "${runs[0]}")
echo "widget-config-test: clock run ${runs[0]} ($clock_px px; the 5 x 16 px %H:%M cell allows up to 80, 'cpu N%' would be 81..128)"
[[ "$clock_px" -le 80 ]] \
    || fail "widgets:[clock]: run is $clock_px px wide, wider than the %H:%M clock's 80 px cell allows (and inside 'cpu N%''s 81..128 range) — looks like cpu text, not the clock"

kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"
echo "widget-config-test: PASS — widgets:[cpu] showed one $cpu_px px run, SIGUSR2 to widgets:[clock] swapped it for one $clock_px px run (no cpu text, a clock)"
