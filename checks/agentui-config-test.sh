#!/usr/bin/env bash
# Headless check of the agentica window's settings: the `agentui`
# section of the user's overrides.json over /etc/swc/agentui.json's defaults
# and allowlist (`$SWC_AGENTUI_CONFIG` stands in for it here).
#
# One headless output (1920x1080, pixman), no window rule: the window tiles
# workspace 1. The measure is the sidebar: its background (1e 2a 3a) is
# `sidebarColumns` cells wide, so the longest run of that colour in one pixel
# row below the sidebar's text is 18 × the cell width, less what the focus
# border covers (a fixed few px). Halving the cell (16x32 → 8x16) therefore
# takes exactly 18 × 8 = 144 px off the run, whatever the border.
#
#   1. all keys overridable, no overrides file → font 16x32, run R;
#   2. overrides.json {"agentui":{"font":"8x16"}} (mode 0600) + SIGUSR2 → the
#      run drops by 144 px (R8 = R − 144) and the window logs `font 8x16`;
#   3. a bad edit (invalid JSON) + SIGUSR2 → the warning names overrides.json,
#      the running config is kept (run still R8);
#   4. the file made group-writable + SIGUSR2 → the ownership warning, run R8;
#   5. a fresh window under `overridable: []` with the same font override →
#      run R again and `agentui.font is not user-administrable` in stderr;
#   6. SIGTERM → exit 0.
#
# No VM and no GPU, ~10 s. Run from the repo root inside `nix develop` (or via
# `make agentui-config-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
agentui="out/agentui/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$agentui" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "agentui-config-test: $b missing — run 'make build' first" >&2; exit 1; }
done

compositor_pid=""
window_pid=""
workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"

cleanup() {
    for p in "$window_pid" "$compositor_pid"; do
        [[ -n "$p" ]] && kill "$p" 2>/dev/null || true
        [[ -n "$p" ]] && wait "$p" 2>/dev/null || true
    done
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "agentui-config-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -20 "$workdir/compositor.log" >&2
    for f in "$workdir"/window*.err; do
        [[ -f "$f" ]] && { echo "--- $(basename "$f") ---" >&2; tail -20 "$f" >&2; }
    done
    exit 1
}

sidebar_rgb="1e 2a 3a"   # core.chat.ChatWindow.SidebarBackground

# The longest run of $2 ("rr gg bb") in pixel row $3 of a PPM file.
run_in_row() {
    local ppm="$1" rgb="$2" y="$3" header width
    header=$(head -n 3 "$ppm" | wc -c) # "P6\n<w> <h>\n255\n"
    width=$(sed -n 2p "$ppm" | cut -d' ' -f1)
    od -An -v -tx1 -w3 -j "$((header + y * width * 3))" -N "$((width * 3))" "$ppm" \
        | awk -v c=" $rgb" '$0 == c { n++; if (n > m) m = n; next } { n = 0 } END { print m + 0 }'
}

shot_run() {
    grim -t ppm -o HEADLESS-1 "$workdir/shot.ppm" || fail "grim -o HEADLESS-1 failed"
    local h
    h=$(sed -n 2p "$workdir/shot.ppm" | cut -d' ' -f2)
    run_in_row "$workdir/shot.ppm" "$sidebar_rgb" "$((h * 3 / 4))"
}

# wait_run <want> <description> — up to 5 s for the sidebar run to equal <want>
run=0
wait_run() {
    for _ in $(seq 1 50); do
        run=$(shot_run)
        [[ "$run" -eq "$1" ]] && return 0
        sleep 0.1
    done
    fail "$2: sidebar run $run px, want $1"
}

policy="$workdir/agentui.json"
overrides="$workdir/config/swc/overrides.json"
mkdir -p "$(dirname "$overrides")"
printf '{}' > "$workdir/config.json"
printf '{"defaults":{},"overridable":["font","sidebarColumns","wipeOnLock","transcriptLines"]}' > "$policy"

echo "agentui-config-test: starting compositor (headless, pixman, 1 virtual output)"
SWC_CONFIG="$workdir/config.json" XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    XDG_CONFIG_HOME="$workdir/config" "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!
for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"

export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config" \
    SWC_AGENTUI_CONFIG="$policy"
unset SWC_OVERRIDES

start_window() { # $1 = stderr file
    "$agentui" > /dev/null 2> "$1" &
    window_pid=$!
    for _ in $(seq 1 50); do
        grep -qF '"appId":"agentica"' <<< "$("$swcmsg" list-windows)" && return 0
        kill -0 "$window_pid" 2>/dev/null || fail "the window exited before mapping"
        sleep 0.1
    done
    fail "list-windows never showed appId agentica within 5 s"
}

stop_window() {
    kill -TERM "$window_pid"
    local st=0
    wait "$window_pid" || st=$?
    window_pid=""
    [[ "$st" -eq 0 ]] || fail "the window exited $st after SIGTERM, want 0"
}

# ── 1. no overrides: 16x32 ──
start_window "$workdir/window1.err"
r16=0
for _ in $(seq 1 50); do
    r16=$(shot_run)
    [[ "$r16" -gt 0 ]] && break
    sleep 0.1
done
[[ "$r16" -gt 0 ]] || fail "no sidebar-colour run on HEADLESS-1"
grep -qF '[agentica-ui] config: font 16x32, sidebarColumns 18,' "$workdir/window1.err" \
    || fail "the window did not log the default config"
echo "agentui-config-test: defaults — font 16x32, sidebar run $r16 px"
r8=$((r16 - 18 * 8))   # ChatWindow.SidebarCols × the 8 px the cell loses

# ── 2. user override font 8x16, hot-applied on SIGUSR2 ──
printf '{"strut":{},"agentui":{"font":"8x16"}}' > "$overrides"
chmod 600 "$overrides"
kill -USR2 "$window_pid"
wait_run "$r8" "font 8x16 + SIGUSR2 did not halve the cell"
grep -qF '[agentica-ui] config: font 8x16, ' "$workdir/window1.err" || fail "no 'font 8x16' config line"
echo "agentui-config-test: overrides font 8x16 + SIGUSR2 — sidebar run $r16 → $run px"

# ── 3. a bad edit keeps the running config ──
printf '{"agentui":{"font":' > "$overrides"
kill -USR2 "$window_pid"
for _ in $(seq 1 50); do
    grep -qF "rejected; keeping the running config" "$workdir/window1.err" && break
    sleep 0.1
done
grep -qF "[agentica-ui] config: $overrides: invalid JSON" "$workdir/window1.err" \
    || fail "the bad edit's warning does not name $overrides"
grep -qF "[agentica-ui] config: $overrides rejected; keeping the running config" "$workdir/window1.err" \
    || fail "the bad edit did not keep the running config"
sleep 0.3
wait_run "$r8" "the bad edit changed the cell"
echo "agentui-config-test: invalid JSON + SIGUSR2 — warning names overrides.json, run stays $run px"

# ── 4. group-writable file: refused (the ownership check) ──
printf '{"agentui":{"font":"16x32"}}' > "$overrides"
chmod 664 "$overrides"
kill -USR2 "$window_pid"
for _ in $(seq 1 50); do
    grep -qF "$overrides is writable by group or others" "$workdir/window1.err" && break
    sleep 0.1
done
grep -qF "[agentica-ui] config: $overrides is writable by group or others (mode 0664)" "$workdir/window1.err" \
    || fail "a group-writable overrides.json was not refused"
sleep 0.3
wait_run "$r8" "the group-writable file was applied"
echo "agentui-config-test: mode 0664 + SIGUSR2 — refused, run stays $run px"
stop_window

# ── 5. admin lock: overridable [] ──
printf '{"defaults":{},"overridable":[]}' > "$policy"
printf '{"agentui":{"font":"8x16"}}' > "$overrides"
chmod 600 "$overrides"
start_window "$workdir/window2.err"
wait_run "$r16" "overridable [] did not ignore the user's font"
grep -qF "[agentica-ui] config: $overrides: agentui.font is not user-administrable (not in the overridable list); ignored" \
    "$workdir/window2.err" || fail "no locked-key warning naming agentui.font and $overrides"
grep -qF '[agentica-ui] config: font 16x32, ' "$workdir/window2.err" || fail "the locked window is not 16x32"
echo "agentui-config-test: overridable [] — font 8x16 ignored with the warning, run $run px"

# ── 6. SIGTERM ──
stop_window
for f in "$workdir"/window*.err; do
    grep -qiE "protocol error|error [0-9]+:" "$f" && fail "Wayland protocol error in $(basename "$f")"
done

echo "agentui-config-test: PASS — sidebar run 16x32 $r16 px, user 8x16 $r8 px (SIGUSR2), bad edit and mode 0664 keep it, overridable [] locks font"
