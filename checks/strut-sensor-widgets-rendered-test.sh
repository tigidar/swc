#!/usr/bin/env bash
# Headless check that strut's memory widget reaches the screen
# (backlog entry strut-sensor-widgets-rendered).
#
# One headless output (1920x1080, pixman), strut's default top panel
# (1920x32) with `--no-status` (no workspace slot), so the bar is the sensor
# slots cpu, memory, disk, temperature, network, battery and then the clock
# (the default `widgets` order), all in
# Clock.Fg (cd d6 f4), packed against the right end (PanelView.slots). Each
# sensor slot's text ends in two spaces (Spleen 16x32: a >= 32 px gap); a
# single space inside a slot's text ("no reading") is a ~20 px gap. So the
# clock-colour columns of panel rows 0..31, split at gaps of >= 28 empty
# columns, are the seven slots, left to right.
#
#   1. Before strut: 0 clock-colour px in the panel rows.
#   2. With strut: exactly 7 runs, and the second (memory) run is as wide as
#      the text the slot draws: more than (n-1) x 16 px and at most n x 16 px
#      for n characters. Thermal and battery may show "no reading" /
#      "no battery" on a box without those sources — that is correct degrade,
#      and they are still one run each.
#
# The memory slot's text is its default format `mem: {used} / {total}`
# (WidgetConfig.defaultFormat), not the compact `N%` that
# `strut --probe memory` prints first. Its `{used}`/`{total}` are
# MemFormat.sizedPair, the same pair the probe's `used <U> of <T> (P%)` line
# prints, so the expected text is rebuilt from that line. It is read before
# strut starts and again after the screenshot; a width between the two
# readings' lengths passes (a used value crossing 9.9G → 10.0G mid-run).
#
# No VM and no GPU: headless backend + pixman renderer, ~5 s. Run from the
# repo root inside `nix develop` (or via `make strut-sensor-widgets-rendered-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-sensor-widgets-rendered-test: $b missing — run 'make build' first" >&2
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
    echo "strut-sensor-widgets-rendered-test: FAIL — $*" >&2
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

# The clock-colour runs of the panel rows as "<first>-<last>" column pairs,
# left to right, split at gaps of >= 28 empty columns. dd reads only the
# panel's rows, so no reader quits early (SIGPIPE under pipefail).
runs_in() {
    local header
    header=$(head -n 3 "$1" | wc -c) # "P6\n<w> <h>\n255\n"
    dd if="$1" iflag=skip_bytes,count_bytes skip="$header" count=$((width * thickness * 3)) status=none \
        | od -An -v -tx1 -w3 \
        | awk -v w="$width" -v rgb=" $clock_rgb" '
            $0 == rgb { lit[(NR - 1) % w] = 1 }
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
            }'
}

# `mem: <U> / <T>` from the probe's `used <U> of <T> (P%)` detail line.
mem_slot_text() {
    local line
    line=$("$strut" --probe memory | grep -m 1 '^used ') \
        || fail "strut --probe memory printed no 'used <U> of <T>' line"
    [[ "$line" =~ ^used\ ([^ ]+)\ of\ ([^ ]+)\ \( ]] \
        || fail "strut --probe memory: unparsable used line '$line'"
    echo "mem: ${BASH_REMATCH[1]} / ${BASH_REMATCH[2]}"
}

mem_text=$(mem_slot_text)
echo "strut-sensor-widgets-rendered-test: memory slot text (default format, from strut --probe memory) → '$mem_text' (${#mem_text} chars)"

echo "strut-sensor-widgets-rendered-test: starting compositor (headless, pixman, 1 virtual output)"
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

before=$(runs_in "$(shot before)")
echo "strut-sensor-widgets-rendered-test: before strut — clock-colour runs [${before}]"
[[ -z "$before" ]] || fail "clock colour in the panel rows before strut started: $before"

"$strut" --no-status > "$workdir/strut.out" 2> "$workdir/strut.err" &
strut_pid=$!

for _ in $(seq 1 40); do
    grep -qF "[strut] top panel 1920x32" "$workdir/strut.err" && break
    sleep 0.25
done
grep -qF "[strut] top panel 1920x32" "$workdir/strut.err" \
    || fail "strut never logged '[strut] top panel 1920x32'"

# The sensor slots fill in on the first tick after the configure; poll.
runs=()
for _ in $(seq 1 20); do
    read -r -a runs <<< "$(runs_in "$(shot after)")"
    [[ ${#runs[@]} -eq 7 ]] && break
    sleep 0.25
done
echo "strut-sensor-widgets-rendered-test: with strut — ${#runs[@]} clock-colour runs: ${runs[*]}"
[[ ${#runs[@]} -eq 7 ]] \
    || fail "expected 7 runs (cpu memory disk temperature network battery clock), saw ${#runs[@]}: ${runs[*]}"

mem_text_after=$(mem_slot_text)
min_chars=$(( ${#mem_text} < ${#mem_text_after} ? ${#mem_text} : ${#mem_text_after} ))
max_chars=$(( ${#mem_text} > ${#mem_text_after} ? ${#mem_text} : ${#mem_text_after} ))
[[ "$mem_text_after" == "$mem_text" ]] || mem_text="$mem_text' / '$mem_text_after"

mem_first=${runs[1]%-*}
mem_last=${runs[1]#*-}
mem_px=$((mem_last - mem_first + 1))
lo=$(((min_chars - 1) * 16))
hi=$((max_chars * 16))
echo "strut-sensor-widgets-rendered-test: memory run x=$mem_first..$mem_last ($mem_px px), '$mem_text' allows $((lo + 1))..$hi px"
[[ "$mem_px" -gt "$lo" && "$mem_px" -le "$hi" ]] \
    || fail "memory run is $mem_px px wide; '$mem_text' ($min_chars..$max_chars x 16 px cells) allows $((lo + 1))..$hi"

kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"
echo "strut-sensor-widgets-rendered-test: PASS — memory slot '$mem_text' drawn ($mem_px px wide, run 2 of 7), 0 clock-colour px before strut"
