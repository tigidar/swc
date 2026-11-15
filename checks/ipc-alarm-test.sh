#!/usr/bin/env bash
# Headless check that an IPC denial and a parse error both produce
# a greppable log line and a pushed `Alarm` frame to every subscriber — no
# rate limit, no dedup.
#
# Case 1: three `spawn` commands denied on swc-ro.sock (Observe) each add
# exactly one `[ipc] ALARM kind=ipc-denied ...` log line and exactly one
# alarm frame to a subscriber on the same socket. Case 2: a raw malformed
# command on swc-ctl.sock adds one `ipc-parse-error` log line and a 4th alarm
# frame. Throughout, the subscriber stays connected and `get-status` still
# answers — an alarm never disturbs other IPC traffic.
#
# `ipc-peer-uid` is not exercised here: a single-user check cannot become
# another uid (same limit as ipc-hardening-test.sh's); IpcAlarmsSpec covers its line.
#
# No VM and no GPU: headless backend + pixman renderer. Run from the repo
# root inside `nix develop` (or via `make ipc-alarm-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "ipc-alarm-test: $b missing — run 'make build' first" >&2; exit 1; }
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
    echo "ipc-alarm-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$log" >&2
    echo "--- frames ---" >&2
    cat "$workdir/frames" >&2 2>/dev/null || true
    exit 1
}

echo "ipc-alarm-test: building the probe client"
cc -o "$workdir/ipc-raw-client" checks/ipc-raw-client.c

echo "ipc-alarm-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$log" 2>&1 &
compositor_pid=$!

# The three sockets are created in list order, so waiting on
# swc-ro.sock (the last one) guarantees all three already exist.
for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/swc-ro.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/swc-ro.sock" ]] || fail "compositor never created the IPC sockets"

# ── Step 1: subscribe on swc-ro.sock ──
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ro.sock subscribe > "$workdir/frames" &
subscriber_pid=$!
sleep 0.5
[[ -s "$workdir/frames" ]] || fail "subscriber got no first frame"

# ── Step 2: three denied spawns on swc-ro.sock ──
for _ in 1 2 3; do
    status=0
    XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ro.sock spawn true > /dev/null || status=$?
    [[ "$status" -eq 1 ]] || fail "spawn on swc-ro.sock exited $status, expected 1"
done
sleep 0.5

# ── Step 3: exactly 3 ipc-denied log lines, exact shape ──
denied_lines=$(grep -c '^\[ipc\] ALARM kind=ipc-denied socket=swc-ro\.sock granted=observe pid=[0-9]\+ cmd=spawn required=privileged$' "$log" || true)
[[ "$denied_lines" -eq 3 ]] || fail "compositor log has $denied_lines ipc-denied alarm lines, expected 3"
echo "ipc-alarm-test: 3 ipc-denied log lines — $(grep '^\[ipc\] ALARM kind=ipc-denied' "$log" | tail -1)"

# ── Step 4: frames gained exactly 3 alarm lines; no status frame (a denial changes no state) ──
lines=$(wc -l < "$workdir/frames")
[[ "$lines" -eq 4 ]] || fail "frames has $lines lines after the first frame + 3 denials, expected 4"
alarm_lines=$(tail -n +2 "$workdir/frames" | grep -c '"type":"alarm"' || true)
[[ "$alarm_lines" -eq 3 ]] || fail "frames has $alarm_lines alarm-typed lines after the first frame, expected 3"
for n in 2 3 4; do
    line="$(sed -n "${n}p" "$workdir/frames")"
    echo "$line" | grep -q '"kind":"ipc-denied"'   || fail "frames line $n has no kind=ipc-denied: $line"
    echo "$line" | grep -q '"command":"spawn"'     || fail "frames line $n has no command=spawn: $line"
    echo "$line" | grep -q '"tier":"observe"'       || fail "frames line $n has no tier=observe: $line"
done
echo "ipc-alarm-test: frames gained exactly 3 alarm lines — $(sed -n '4p' "$workdir/frames")"

# ── Step 5: a malformed command on swc-ctl.sock adds one ipc-parse-error log line and a 4th alarm frame ──
printf '{"cmd":"nope"}\n' | "$workdir/ipc-raw-client" "$runtime_dir/swc-ctl.sock" > /dev/null
sleep 0.5
parse_error_lines=$(grep -c '^\[ipc\] ALARM kind=ipc-parse-error socket=swc-ctl\.sock granted=control' "$log" || true)
[[ "$parse_error_lines" -eq 1 ]] || fail "compositor log has $parse_error_lines ipc-parse-error alarm lines, expected 1"
lines5=$(wc -l < "$workdir/frames")
[[ "$lines5" -eq 5 ]] || fail "frames has $lines5 lines after the parse error, expected 5"
sed -n '5p' "$workdir/frames" | grep -q '"kind":"ipc-parse-error"' || fail "frames line 5 has no kind=ipc-parse-error: $(sed -n '5p' "$workdir/frames")"
parse_error_line="$(grep '^\[ipc\] ALARM kind=ipc-parse-error' "$log")"
# The alarm's detail is the error clause plus the sent line, not jsoniter's hex dump.
echo "$parse_error_line" | grep -qv '+--' || fail "ipc-parse-error line still has the hex-dump border: $parse_error_line"
echo "$parse_error_line" | grep -q '{"cmd":"nope"}' || fail "ipc-parse-error line is missing the sent text: $parse_error_line"
echo "ipc-alarm-test: ipc-parse-error on swc-ctl.sock — $parse_error_line"

# ── Step 6: the subscriber is still connected and get-status still answers ──
kill -0 "$subscriber_pid" || fail "subscriber process is no longer running"
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" get-status > "$workdir/status.out"
grep -q '"type":"status"' "$workdir/status.out" || fail "get-status after the alarms: $(cat "$workdir/status.out")"
echo "ipc-alarm-test: subscriber still connected, get-status still answers"

kill "$subscriber_pid" 2>/dev/null || true
wait "$subscriber_pid" 2>/dev/null || true
subscriber_pid=""

echo "ipc-alarm-test: PASS — 3 denied spawns and 1 parse error each logged one greppable ALARM line and pushed one alarm frame, subscriber and other IPC traffic unaffected"
