#!/usr/bin/env bash
# Headless check that strut's cpu widget reaches the screen with a reading
# (backlog entry strut-cpu-widget-rendered).
#
# Same panel as strut-net-widget-rendered-test.sh: one headless output
# (1920x1080, pixman), strut's default top panel (1920x32) with `--no-status`,
# so the bar is the sensor slots cpu, memory, disk, temperature, network,
# battery and then the clock (the default `widgets` order), all in
# Clock.Fg (cd d6 f4), packed against the right end
# (PanelView.slots). Clock-colour columns of panel rows 0..31, split at gaps
# of >= 28 empty columns, are the seven slots; the cpu slot is the first.
#
#   1. Before strut: 0 clock-colour px in the panel rows.
#   2. With strut: exactly 7 runs, and the first (cpu) run is `cpu N%`
#      (CpuFormat.compact, N in 0..100): 6..8 characters, so more than 5 x 16
#      and at most 8 x 16 px wide.
#   3. The cpu slot carries a reading, not the first tick's `cpu --` (no
#      delta yet): the columns after `cpu ` hold glyphs that span many rows
#      (digits and `%`), where `--` lights only the dash's few rows. Polled
#      for up to 5 s, since the reading appears on the second 1 s tick.
#
# The acquisition path itself is strut-probe-test.sh's (`strut --probe cpu`,
# no compositor); this is the "does it reach the screen" half. No VM and no
# GPU: headless backend + pixman renderer, ~5 s. Run from the repo root
# inside `nix develop` (or via `make strut-cpu-widget-rendered-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-cpu-widget-rendered-test: $b missing — run 'make build' first" >&2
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
    echo "strut-cpu-widget-rendered-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    [[ -f "$workdir/strut.err" ]] && { echo "--- strut stderr ---" >&2; tail -30 "$workdir/strut.err" >&2; }
    exit 1
}

width=1920
thickness=32
clock_rgb="cd d6 f4"
# A `-` glyph lights a few rows; a digit or `%` lights most of the 32.
min_reading_rows=12

shot() {
    grim -t ppm -o HEADLESS-1 "$workdir/$1.ppm" || fail "grim -o HEADLESS-1 failed"
    echo "$workdir/$1.ppm"
}

# The clock-colour pixels of the panel rows as one "<x> <y>" line each. dd
# reads only the panel's rows, so no reader quits early (SIGPIPE under
# pipefail).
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

# Distinct lit rows in columns lo..hi.
rows_in() {
    awk -v lo="$2" -v hi="$3" '$1 >= lo && $1 <= hi { r[$2] = 1 } END { n = 0; for (y in r) n++; print n }' "$1"
}

echo "strut-cpu-widget-rendered-test: starting compositor (headless, pixman, 1 virtual output)"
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

lit_in "$(shot before)" > "$workdir/before.lit"
before=$(runs_of "$workdir/before.lit")
echo "strut-cpu-widget-rendered-test: before strut — clock-colour runs [${before}]"
[[ -z "$before" ]] || fail "clock colour in the panel rows before strut started: $before"

"$strut" --no-status > "$workdir/strut.out" 2> "$workdir/strut.err" &
strut_pid=$!

for _ in $(seq 1 40); do
    grep -qF "[strut] top panel 1920x32" "$workdir/strut.err" && break
    sleep 0.25
done
grep -qF "[strut] top panel 1920x32" "$workdir/strut.err" \
    || fail "strut never logged '[strut] top panel 1920x32'"

# The first paint shows `cpu --`; the percentage arrives on the next tick.
runs=()
cpu_rows=0
for _ in $(seq 1 20); do
    lit_in "$(shot after)" > "$workdir/after.lit"
    read -r -a runs <<< "$(runs_of "$workdir/after.lit")"
    if [[ ${#runs[@]} -eq 7 ]]; then
        cpu_first=${runs[0]%-*}
        cpu_last=${runs[0]#*-}
        # Past "cpu " (4 cells; the run starts at c's left bearing, <= 4 px in).
        cpu_rows=$(rows_in "$workdir/after.lit" $((cpu_first + 60)) "$cpu_last")
        [[ "$cpu_rows" -ge "$min_reading_rows" ]] && break
    fi
    sleep 0.25
done
echo "strut-cpu-widget-rendered-test: with strut — ${#runs[@]} clock-colour runs: ${runs[*]}"
[[ ${#runs[@]} -eq 7 ]] \
    || fail "expected 7 runs (cpu memory disk temperature network battery clock), saw ${#runs[@]}: ${runs[*]}"

cpu_px=$((cpu_last - cpu_first + 1))
echo "strut-cpu-widget-rendered-test: cpu run x=$cpu_first..$cpu_last ($cpu_px px; 'cpu N%' allows 81..128), $cpu_rows rows lit after 'cpu '"
[[ "$cpu_px" -gt 80 && "$cpu_px" -le 128 ]] \
    || fail "cpu run is $cpu_px px wide; 'cpu N%' (6..8 x 16 px cells) allows 81..128"
[[ "$cpu_rows" -ge "$min_reading_rows" ]] \
    || fail "cpu slot still shows no reading after 5 s: $cpu_rows rows lit after 'cpu ' (a reading lights >= $min_reading_rows; 'cpu --' only the dash rows)"

kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"
echo "strut-cpu-widget-rendered-test: PASS — cpu slot drawn with a reading ($cpu_px px wide, $cpu_rows rows after 'cpu ', run 1 of 7), 0 clock-colour px before strut"
