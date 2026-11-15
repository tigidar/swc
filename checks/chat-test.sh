#!/usr/bin/env bash
# Headless check that the agent chat overlay opens, submits, and
# renders the echo backend's answer.
#
# The headless backend has no keyboard, so the overlay is driven over IPC:
# `swcmsg chat hello` opens it and submits `hello`, as Super+A, typing and
# Enter would. Before, `grim -o HEADLESS-1` has no pixel of the agent colour
# (A0D0A0) nor of the user colour (E0E0E0); after, it has both — the user
# line `hello` and, one loop iteration later, the echo line `echo: hello`.
# A second query checks the echo answers again (the first one's Done ended it).
#
# No VM and no GPU: headless backend + pixman renderer, ~5s. Run from the repo
# root inside `nix develop` (or via `make chat-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "chat-test: $b missing — run 'make build' first" >&2; exit 1; }
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""

cleanup() {
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "chat-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    exit 1
}

# Pixels of colour $2 ("rr gg bb", lower-case hex) in `grim -o HEADLESS-1`.
pixels() {
    local ppm="$workdir/$1.ppm" header
    grim -t ppm -o HEADLESS-1 "$ppm" || fail "grim -o HEADLESS-1 failed"
    header=$(head -n 3 "$ppm" | wc -c) # "P6\n<w> <h>\n255\n"
    tail -c +"$((header + 1))" "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $2$" || true
}

echo "chat-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    SWC_CONFIG="$workdir/no-such-config.json" \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created the IPC socket"
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0

# Baseline counts, not asserted to be zero: a host's start-up terminal can
# already show a few px of these colours (antialiased prompt text), so the
# precondition compares deltas rather than requiring an empty screen.
agent0=$(pixels before "a0 d0 a0")
user0=$(pixels before-user "e0 e0 e0")

"$swcmsg" chat hello > "$workdir/chat.out" || fail "swcmsg chat hello: $(cat "$workdir/chat.out")"
grep -q '"type":"ok"' "$workdir/chat.out" || fail "swcmsg chat hello: $(cat "$workdir/chat.out")"

agent1="$agent0"
for _ in $(seq 1 20); do
    agent1=$(pixels after "a0 d0 a0")
    [[ "$agent1" -gt "$agent0" ]] && break
    sleep 0.25
done
user1=$(pixels after-user "e0 e0 e0")
[[ "$agent1" -gt "$agent0" ]] || fail "no echo line: A0D0A0 did not grow after 'swcmsg chat hello' (${agent0} -> ${agent1} px)"
[[ "$user1" -gt "$user0" ]] || fail "no user line: E0E0E0 did not grow after 'swcmsg chat hello' (${user0} -> ${user1} px)"
echo "chat-test: after 'chat hello' — agent A0D0A0 ${agent0} -> ${agent1} px, user E0E0E0 ${user0} -> ${user1} px"

# A second query is answered too: the first one's Done cleared the pending id.
"$swcmsg" chat again > "$workdir/chat2.out" || fail "swcmsg chat again: $(cat "$workdir/chat2.out")"
agent2=0
for _ in $(seq 1 20); do
    agent2=$(pixels again "a0 d0 a0")
    [[ "$agent2" -gt "$agent1" ]] && break
    sleep 0.25
done
[[ "$agent2" -gt "$agent1" ]] || fail "second echo not rendered (A0D0A0 ${agent1} -> ${agent2} px)"
echo "chat-test: after 'chat again' — agent A0D0A0 ${agent2} px"

kill -0 "$compositor_pid" 2>/dev/null || fail "compositor died"
echo "chat-test: PASS — overlay opened over IPC, user line and echo line rendered"
