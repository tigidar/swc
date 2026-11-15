#!/usr/bin/env bash
# Headless check that strut's disk widget reaches the screen
# (backlog entry strut-disk-widget-rendered).
#
# Same panel as strut-sensor-widgets-rendered-test.sh: one headless output
# (1920x1080, pixman), strut's default top panel (1920x32) with `--no-status`,
# so the bar is the sensor slots cpu, memory, disk, temperature, network,
# battery and then the clock (the default `widgets` order), all in
# Clock.Fg (cd d6 f4), packed against the right end (PanelView.slots).
# Clock-colour columns of panel rows 0..31, split at gaps of >= 28 empty
# columns, are the seven slots; the disk slot is the third.
#
#   1. `strut --probe disk`'s first line (DiskFormat.compact) is a mount and
#      a percentage (`/ 41%`), not `disk --`: every host has a local root in
#      /proc/self/mountinfo.
#   2. Before strut: 0 clock-colour px in the panel rows.
#   3. With strut: exactly 7 runs, and the third (disk) run is as wide as
#      that line: more than (n-1) x 16 px and at most n x 16 px for n
#      characters (`disk --` is 7 cells, `/ N%` 4..6).
#
# The acquisition path itself is strut-probe-test.sh's (`strut --probe disk`,
# no compositor); this is the "does it reach the screen" half. No VM and no
# GPU: headless backend + pixman renderer, ~5 s. Run from the repo root
# inside `nix develop` (or via `make strut-disk-widget-rendered-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-disk-widget-rendered-test: $b missing — run 'make build' first" >&2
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
    echo "strut-disk-widget-rendered-test: FAIL — $*" >&2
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

disk_text=$("$strut" --probe disk | head -n 1)
[[ -n "$disk_text" ]] || fail "strut --probe disk printed an empty compact line"
[[ "$disk_text" =~ ^/[^\ ]*\ [0-9]{1,3}%$ ]] \
    || fail "strut --probe disk compact line is '$disk_text', not '<mount> N%' (no local root mount?)"
disk_chars=${#disk_text}
echo "strut-disk-widget-rendered-test: strut --probe disk → '$disk_text' ($disk_chars chars)"

echo "strut-disk-widget-rendered-test: starting compositor (headless, pixman, 1 virtual output)"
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
echo "strut-disk-widget-rendered-test: before strut — clock-colour runs [${before}]"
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
echo "strut-disk-widget-rendered-test: with strut — ${#runs[@]} clock-colour runs: ${runs[*]}"
[[ ${#runs[@]} -eq 7 ]] \
    || fail "expected 7 runs (cpu memory disk temperature network battery clock), saw ${#runs[@]}: ${runs[*]}"

disk_first=${runs[2]%-*}
disk_last=${runs[2]#*-}
disk_px=$((disk_last - disk_first + 1))
lo=$(((disk_chars - 1) * 16))
hi=$((disk_chars * 16))
echo "strut-disk-widget-rendered-test: disk run x=$disk_first..$disk_last ($disk_px px), '$disk_text' allows $((lo + 1))..$hi px"
[[ "$disk_px" -gt "$lo" && "$disk_px" -le "$hi" ]] \
    || fail "disk run is $disk_px px wide; '$disk_text' ($disk_chars x 16 px cells) allows $((lo + 1))..$hi"

kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"
echo "strut-disk-widget-rendered-test: PASS — disk slot '$disk_text' drawn ($disk_px px wide, run 3 of 7), 0 clock-colour px before strut"
