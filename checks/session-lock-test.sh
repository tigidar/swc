#!/usr/bin/env bash
# Headless end-to-end check of ext-session-lock-v1.
#
# Two virtual outputs, pixman. swaylock A locks the compositor and draws its
# lock surfaces; a second swaylock B is rejected while A lives; A is killed
# with SIGKILL and the compositor stays locked (the solid cover shows, pixel
# checked with grim); swaylock C may then take the abandoned lock over.
#
# Tools not in the devShell come from nixpkgs (SWAYLOCK / GRIM override).
# Run from the repo root inside `nix develop` (or `make session-lock-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
if [[ ! -x "$binary" ]]; then
    echo "session-lock-test: $binary missing — run 'make build' first" >&2
    exit 1
fi

tool() { # tool <name> -> path to bin/<name> from nixpkgs
    command -v "$1" 2>/dev/null || echo "$(nix build --no-link --print-out-paths "nixpkgs#$1")/bin/$1"
}
swaylock="${SWAYLOCK:-$(tool swaylock)}"
grim="${GRIM:-$(tool grim)}"

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
pids=()

cleanup() {
    for p in "${pids[@]}"; do kill -9 "$p" 2>/dev/null || true; done
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

log="$workdir/compositor.log"
fail() {
    echo "session-lock-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    grep -v onKeyboardKey "$log" | tail -30 >&2
    exit 1
}
wait_log() { # wait_log <count> <pattern>
    for _ in $(seq 1 80); do
        [[ $(grep -c -- "$2" "$log" || true) -ge $1 ]] && return 0
        sleep 0.25
    done
    fail "no $1 x '$2' in the compositor log"
}
alive() { kill -0 "$compositor_pid" 2>/dev/null || fail "compositor died"; }

# Pixel (x, y) of the first output as "r g b", from grim's binary PPM.
pixel() {
    XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 \
        "$grim" -t ppm -o HEADLESS-1 "$workdir/shot.ppm"
    python3 - "$workdir/shot.ppm" "$1" "$2" <<'EOF'
import sys
data = open(sys.argv[1], 'rb').read()
fields, pos = [], 0
while len(fields) < 4:
    while data[pos:pos+1].isspace(): pos += 1
    if data[pos:pos+1] == b'#':
        pos = data.index(b'\n', pos); continue
    end = pos
    while not data[end:end+1].isspace(): end += 1
    fields.append(data[pos:end]); pos = end
pos += 1
w = int(fields[1]); x, y = int(sys.argv[2]), int(sys.argv[3])
i = pos + (y * w + x) * 3
print(data[i], data[i+1], data[i+2])
EOF
}

echo "session-lock-test: starting compositor (headless, pixman, 2 virtual outputs)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=2 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$log" 2>&1 &
compositor_pid=$!
pids+=("$compositor_pid")

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"

lock() { # lock <colour> -> pid of a swaylock filling every output with <colour>
    XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 \
        "$swaylock" --color "$1" > "$workdir/swaylock-$1.log" 2>&1 &
    echo $!
}

before="$(pixel 960 540)"
echo "session-lock-test: unlocked pixel: $before"

a="$(lock ff0000)"; pids+=("$a")
wait_log 1 "session lock: locked"
wait_log 2 "session lock: surface on"
sleep 1
locked_px="$(pixel 960 540)"
echo "session-lock-test: swaylock A locked, pixel: $locked_px"
[[ "$locked_px" == "255 0 0" ]] || fail "lock surface not shown (pixel $locked_px, want 255 0 0)"

b="$(lock 00ff00)"; pids+=("$b")
wait_log 1 "session lock: rejected"
echo "session-lock-test: swaylock B rejected while A lives"

kill -9 "$a"
wait_log 1 "lock client gone without unlock, staying locked"
sleep 1
alive
cover_px="$(pixel 960 540)"
echo "session-lock-test: swaylock A SIGKILLed, pixel: $cover_px"
[[ "$cover_px" == "12 12 20" || "$cover_px" == "13 13 20" ]] \
    || fail "cover not shown after SIGKILL (pixel $cover_px)"
[[ "$cover_px" != "$before" ]] || fail "screen shows the unlocked desktop after SIGKILL"
grep -q "session lock: unlocked" "$log" && fail "compositor unlocked after SIGKILL"

c="$(lock 0000ff)"; pids+=("$c")
wait_log 2 "session lock: locked"
sleep 1
relock_px="$(pixel 960 540)"
echo "session-lock-test: swaylock C took the abandoned lock over, pixel: $relock_px"
[[ "$relock_px" == "0 0 255" ]] || fail "new lock surface not shown (pixel $relock_px)"
alive

grep "session lock" "$log"
echo "session-lock-test: PASS — locked, second lock rejected, SIGKILL leaves it locked, relock accepted"
