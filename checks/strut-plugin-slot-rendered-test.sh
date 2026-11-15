#!/usr/bin/env bash
# Headless check that a WASM plugin's slot reaches the screen
# (backlog entry strut-plugin-slot-rendered).
#
# One headless output (1920x1080, pixman), strut's default top panel
# (1920x32) with `--no-status` and a clock-only widget list, so the bar is
# the gear (fa b3 87, at the start), any plugin slots, then the clock — the
# plugin slots sit just before the clock (PanelView.tagged). Clock.Fg
# (cd d6 f4) columns of panel rows 0..31, split at gaps of >= 28 empty
# columns, are the text runs.
#
#   1. No plugin: one Clock.Fg run (the clock), 0 error-colour (f3 8b a8) px.
#   2. `--plugin clock.wasm` (the SDK's Clock, `strut:widget@0.1.0`):
#      `[plugin clock] render 2 draws 112x32`; two Clock.Fg runs — the
#      plugin's `tick N` (at most 112 px, ending before the clock) and the
#      clock where it was in 1; two grims 1.5 s apart differ only inside
#      the plugin's 112 px slot (the clock's own run untouched).
#   3. `--plugin spin.wasm` (poll-interval-ms never returns): after
#      `[plugin spin] dead` the slot is the `!spin` placeholder — one
#      f3 8b a8 run, more than 4 x 16 px and at most 5 x 16 px wide.
#
# The plugin's `bg` rectangle is the panel's own background after the
# compositor's blend (20 20 31 here), so the slot is located by its text
# and the tick diff, not by a background run.
#
# `make plugin-test` covers the life cycle from strut's stderr; this is the
# pixel half. The SDK's Clock is built by ../strut-widget-example's own
# toolchain (design §7), so, like plugin-test, this check is not in
# `make test` and exits 77 without CLOCK_WASM. Run from the repo root
# inside `nix develop` (or via `make strut-plugin-slot-rendered-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

CLOCK_WASM="${CLOCK_WASM:-$(dirname "$root")/strut-widget-example/target/scala-3.8.3-RC1-wasm.4/strut-widget-example-fastopt/main.wasm}"
SPIN_WASM="${SPIN_WASM:-out/wasm-fixtures/spin.wasm}"

if [[ ! -f "$CLOCK_WASM" ]]; then
    echo "strut-plugin-slot-rendered-test: SKIP — $CLOCK_WASM missing; build it with:" >&2
    echo "  cd ../strut-widget-example && sbt fastLinkJS" >&2
    exit 77
fi

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut" "$SPIN_WASM"; do
    if [[ ! -e "$b" ]]; then
        echo "strut-plugin-slot-rendered-test: $b missing — run 'make build fixture' first" >&2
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
    echo "strut-plugin-slot-rendered-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    [[ -f "$workdir/strut.err" ]] && { echo "--- strut stderr ---" >&2; tail -30 "$workdir/strut.err" >&2; }
    exit 1
}

width=1920
thickness=32
clock_rgb="cd d6 f4"
error_rgb="f3 8b a8"
slot_w=112

shot() {
    grim -t ppm -o HEADLESS-1 "$workdir/$1.ppm" || fail "grim -o HEADLESS-1 failed"
    echo "$workdir/$1.ppm"
}

# The runs of colour $2 in the panel rows of $1 as "<first>-<last>" column
# pairs, left to right, split at gaps of >= 28 empty columns. dd reads only
# the panel's rows, so no reader quits early (SIGPIPE under pipefail).
runs_in() {
    local header
    header=$(head -n 3 "$1" | wc -c) # "P6\n<w> <h>\n255\n"
    dd if="$1" iflag=skip_bytes,count_bytes skip="$header" count=$((width * thickness * 3)) status=none \
        | od -An -v -tx1 -w3 \
        | awk -v w="$width" -v rgb=" $2" '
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

# The first and last differing column of the panel rows of two shots, "none" when equal.
diff_cols() {
    local header
    header=$(head -n 3 "$1" | wc -c)
    cmp -l "$1" "$2" 2>/dev/null \
        | awk -v h="$header" -v w="$width" -v t="$thickness" '
            { p = int(($1 - 1 - h) / 3); if (int(p / w) >= t) next
              x = p % w; if (!m || x < lo) lo = x; if (x > hi) hi = x; m = 1 }
            END { if (m) print lo "-" hi; else print "none" }' || true
}

wait_err() {
    local pattern="$1" tries="$2"
    for _ in $(seq 1 "$tries"); do
        grep -qE -- "$pattern" "$workdir/strut.err" && return 0
        sleep 0.25
    done
    fail "strut never logged /$pattern/"
}

start_strut() {
    : > "$workdir/strut.err"
    "$strut" --no-status --config "$workdir/clock-only.json" --log-plugins "$@" \
        > /dev/null 2> "$workdir/strut.err" &
    strut_pid=$!
    wait_err '^\[strut\] top panel 1920x32' 40
}

# Poll grim until the panel shows `want` Clock.Fg runs; the result is in `runs`.
await_runs() {
    local want="$1" name="$2"
    runs=()
    for _ in $(seq 1 20); do
        read -r -a runs <<< "$(runs_in "$(shot "$name")" "$clock_rgb")"
        [[ ${#runs[@]} -eq $want ]] && return 0
        sleep 0.25
    done
    fail "$name: expected $want Clock.Fg runs, saw ${#runs[@]}: ${runs[*]}"
}

# Not across a minute boundary: the clock's own digits would change between two shots.
avoid_minute_edge() {
    while [[ $((10#$(date +%S))) -ge 55 ]]; do sleep 1; done
}

echo "strut-plugin-slot-rendered-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"

mkdir -p "$workdir/config"
echo '{"widgets": [{"kind": "clock"}]}' > "$workdir/clock-only.json"
cp "$CLOCK_WASM" "$workdir/clock.wasm"
cp "$SPIN_WASM" "$workdir/spin.wasm"
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config"

# ── 1. no plugin: the clock alone ──
start_strut
await_runs 1 noplugin
clock_run=${runs[0]}
clock_first=${clock_run%-*}
err0=$(runs_in "$workdir/noplugin.ppm" "$error_rgb")
[[ -z "$err0" ]] || fail "error colour in the panel with no plugin: $err0"
echo "strut-plugin-slot-rendered-test: no plugin — clock run $clock_run, 0 error-colour px"
stop_strut

# ── 2. the SDK Clock as a plugin slot ──
start_strut --plugin "$workdir/clock.wasm"
wait_err "^\\[plugin clock\\] render [0-9]+ draws ${slot_w}x32$" 40
avoid_minute_edge
await_runs 2 tick1
plugin_run=${runs[0]}
plugin_first=${plugin_run%-*}
plugin_last=${plugin_run#*-}
plugin_px=$((plugin_last - plugin_first + 1))
[[ "${runs[1]}" == "$clock_run" ]] || fail "the clock run moved: $clock_run without the plugin, ${runs[1]} with it"
slot_lo=$((clock_first - 16 - slot_w))
slot_hi=$((clock_first - 1))
[[ "$plugin_first" -ge "$slot_lo" && "$plugin_last" -le "$slot_hi" && "$plugin_px" -le "$slot_w" ]] \
    || fail "plugin text run $plugin_run ($plugin_px px) is not inside its ${slot_w} px slot before the clock ($slot_lo..$slot_hi)"
sleep 1.5
shot tick2 > /dev/null
changed=$(diff_cols "$workdir/tick1.ppm" "$workdir/tick2.ppm")
[[ "$changed" != "none" ]] || fail "the plugin slot did not change in 1.5 s (no tick)"
[[ "${changed%-*}" -ge "$slot_lo" && "${changed#*-}" -lt "$clock_first" ]] \
    || fail "panel columns $changed changed between ticks; only the plugin slot $slot_lo..$slot_hi may"
echo "strut-plugin-slot-rendered-test: plugin clock — text run $plugin_run ($plugin_px px) in slot $slot_lo..$slot_hi, clock run unchanged, one tick changed columns $changed only"
stop_strut

# ── 3. a dead plugin: the !spin placeholder in the error colour ──
start_strut --plugin "$workdir/spin.wasm"
wait_err '^\[plugin spin\] dead' 160
err=()
for _ in $(seq 1 20); do
    read -r -a err <<< "$(runs_in "$(shot spin)" "$error_rgb")"
    [[ ${#err[@]} -eq 1 ]] && break
    sleep 0.25
done
[[ ${#err[@]} -eq 1 ]] || fail "expected one error-colour run (!spin) after dead, saw ${#err[@]}: ${err[*]}"
err_px=$((${err[0]#*-} - ${err[0]%-*} + 1))
placeholder='!spin'
lo=$(((${#placeholder} - 1) * 16))
hi=$((${#placeholder} * 16))
[[ "$err_px" -gt "$lo" && "$err_px" -le "$hi" ]] \
    || fail "error run ${err[0]} is $err_px px; '$placeholder' (${#placeholder} x 16 px cells) allows $((lo + 1))..$hi"
[[ "${err[0]#*-}" -lt "$clock_first" ]] || fail "the !spin run ${err[0]} is not before the clock ($clock_first)"
echo "strut-plugin-slot-rendered-test: plugin spin — dead, '$placeholder' run ${err[0]} ($err_px px) in the error colour"

kill -0 "$strut_pid" 2>/dev/null || fail "strut exited"
echo "strut-plugin-slot-rendered-test: PASS — Clock plugin slot drawn ($plugin_px px of ${slot_w}, ticks change only its slot), dead spin drawn as '$placeholder' ($err_px px, error colour)"
