#!/usr/bin/env bash
# Headless check that `subscribe` pushes a status frame on change
# instead of the client having to poll `get-status`.
#
# `swcmsg subscribe` is started in the background, redirected to a file; a
# `switch-workspace 2` must add exactly one line to that file containing
# `"activeWorkspace":2` (the first line is the subscribe response's own first
# frame); a second `switch-workspace 2` to the same workspace is not a change
# and must add no line (coalescing); killing the subscriber must not wedge
# the compositor (SIGPIPE ignored) — a fresh `swcmsg get-status` still
# answers, and the compositor log shows the subscriber's close.
#
# No KVM on the loop host, so this is a headless shell check, not a
# checks/ipc-test.nix VM case. Run from the repo root inside `nix develop`
# (or via `make subscribe-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "subscribe-test: $b missing — run 'make build' first" >&2; exit 1; }
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
log="$runtime_dir/compositor.log"
compositor_pid=""
subscriber_pid=""

cleanup() {
    [[ -n "$subscriber_pid" ]] && kill "$subscriber_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "subscribe-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$log" >&2
    echo "--- frames.txt ---" >&2
    cat "$workdir/frames.txt" >&2 2>/dev/null || true
    exit 1
}

echo "subscribe-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created the IPC socket"

XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" subscribe > "$workdir/frames.txt" &
subscriber_pid=$!
sleep 0.5
[[ -s "$workdir/frames.txt" ]] || fail "subscriber got no first frame"

XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" switch-workspace 2 > /dev/null
sleep 1

lines=$(wc -l < "$workdir/frames.txt")
[[ "$lines" -eq 2 ]] || fail "frames.txt has $lines lines after one workspace switch, expected 2"
sed -n '2p' "$workdir/frames.txt" | grep -q '"activeWorkspace":2' \
    || fail "line 2 does not report activeWorkspace 2: $(sed -n '2p' "$workdir/frames.txt")"
echo "subscribe-test: switch-workspace 2 — $(sed -n '2p' "$workdir/frames.txt")"

# Same workspace again: no status change, so no new frame.
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" switch-workspace 2 > /dev/null
sleep 1
lines2=$(wc -l < "$workdir/frames.txt")
[[ "$lines2" -eq 2 ]] || fail "a no-op switch-workspace 2 added a frame (now $lines2 lines)"
echo "subscribe-test: repeat switch-workspace 2 — no new frame (coalesced)"

kill "$subscriber_pid" 2>/dev/null || true
wait "$subscriber_pid" 2>/dev/null || true
subscriber_pid=""
sleep 0.5

XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" get-status > "$workdir/status.out" 2>&1
grep -q '"type":"status"' "$workdir/status.out" || fail "get-status after killing the subscriber: $(cat "$workdir/status.out")"
grep -q '\[ipc\] subscriber .* closed' "$log" || fail "compositor log does not show the subscriber's close"

echo "subscribe-test: PASS — 2 frames (first + change), no frame on no-op switch, subscriber close logged, compositor still answers"
