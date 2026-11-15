#!/usr/bin/env bash
# Headless check of the IPC capability-tier authorize
# seam, the tier envelope, and the three tier sockets
# swc.sock (Privileged) / swc-ctl.sock (Control) / swc-ro.sock (Observe).
#
# Cases 1-7, all against swc.sock: (1) a one-shot command's
# reply carries the trailing tier key; (2) a `subscribe` stream's first frame
# and every pushed status frame carry it too; (3) a malformed command still
# gets an enveloped `err` reply through IpcGate's parse branch, not a bare
# one; (4)-(5) swcmsg's `--socket` flag resolves a bare name under
# $XDG_RUNTIME_DIR and accepts an absolute path as given; (6) `--socket`
# naming a socket that doesn't exist fails to connect and exits 1; (7) a
# reply of type `err` exits 1 via `IpcCodec.parseEnvelope`, not swcmsg's old
# substring match.
#
# Cases 8-14: (8) all three socket files exist, mode 600 under a
# permissive ambient umask; (9)-(10) `spawn` (Privileged) is denied on
# swc-ro.sock and swc-ctl.sock, each with its own tier in the reply, and the
# spawned file never appears; (11) `spawn` is admitted on swc.sock; (12)
# `switch-workspace` (Control) is denied on swc-ro.sock, admitted on
# swc-ctl.sock; (13) `subscribe` on swc-ro.sock gets the first frame and a
# pushed frame, both tier "observe"; (14) the compositor log has one
# `[ipc] listening on ... tier=...` line per socket.
#
# Case 15: a `reload-config` on swc-ctl.sock does not apply an
# overrides.json `idle.timeoutSeconds` (its IPC setter is Privileged): rc 1,
# the reply names `idle.timeoutSeconds (needs privileged)`, one ipc-denied
# ALARM line, no reload line for the key; the same reload on swc.sock
# applies it.
#
# No VM and no GPU: headless backend + pixman renderer. Run from the repo
# root inside `nix develop` (or via `make ipc-tiers-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "ipc-tiers-test: $b missing — run 'make build' first" >&2; exit 1; }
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
    echo "ipc-tiers-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$log" >&2
    exit 1
}

echo "ipc-tiers-test: building the probe client"
cc -o "$workdir/ipc-raw-client" checks/ipc-raw-client.c

# A permissive ambient umask (as ipc-hardening-test.sh sets it): case 8 below
# proves socket mode 600 does not rely on it.
umask 022

# A system file with a running idle timeout, and an overrides path
# (no file until case 15).
system_config="$workdir/config.json"
overrides="$workdir/overrides.json"
printf '{"idle":{"timeoutSeconds":300}}\n' > "$system_config"

echo "ipc-tiers-test: starting compositor (headless, pixman, 1 virtual output)"
SWC_CONFIG="$system_config" SWC_OVERRIDES="$overrides" \
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$log" 2>&1 &
compositor_pid=$!

# The three sockets are created in list order (swc.sock,
# swc-ctl.sock, swc-ro.sock), so waiting on swc-ro.sock — the last one —
# guarantees all three already exist.
for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/swc-ro.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/swc-ro.sock" ]] || fail "compositor never created the IPC sockets"

# ── Case 1: a one-shot reply carries the trailing tier key ──
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" get-status > "$workdir/status.out"
grep -q '"type":"status"' "$workdir/status.out" || fail "get-status reply has no status type: $(cat "$workdir/status.out")"
[[ "$(cat "$workdir/status.out")" == *'"tier":"privileged"}' ]] \
    || fail "get-status reply does not end with the tier envelope: $(cat "$workdir/status.out")"
echo "ipc-tiers-test: get-status — $(cat "$workdir/status.out")"

# ── Case 2: subscribe's first frame and pushed frames both carry the tier ──
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" subscribe > "$workdir/frames.txt" &
subscriber_pid=$!
sleep 0.5
[[ -s "$workdir/frames.txt" ]] || fail "subscriber got no first frame"
sed -n '1p' "$workdir/frames.txt" | grep -q '"tier":"privileged"' \
    || fail "subscribe's first frame has no tier: $(sed -n '1p' "$workdir/frames.txt")"

XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" switch-workspace 2 > /dev/null
sleep 1
lines=$(wc -l < "$workdir/frames.txt")
[[ "$lines" -eq 2 ]] || fail "frames.txt has $lines lines after one workspace switch, expected 2"
sed -n '2p' "$workdir/frames.txt" | grep -q '"activeWorkspace":2' \
    || fail "line 2 does not report activeWorkspace 2: $(sed -n '2p' "$workdir/frames.txt")"
sed -n '2p' "$workdir/frames.txt" | grep -q '"tier":"privileged"' \
    || fail "pushed frame has no tier: $(sed -n '2p' "$workdir/frames.txt")"
echo "ipc-tiers-test: subscribe frames both carry tier — $(sed -n '2p' "$workdir/frames.txt")"

kill "$subscriber_pid" 2>/dev/null || true
wait "$subscriber_pid" 2>/dev/null || true
subscriber_pid=""
sleep 0.5

# ── Case 3: a malformed command still gets an enveloped err reply ──
printf '{"cmd":"nope"}\n' | "$workdir/ipc-raw-client" "$runtime_dir/swc.sock" > "$workdir/nope.out"
lines3=$(wc -l < "$workdir/nope.out")
[[ "$lines3" -eq 1 ]] || fail "malformed-command reply is $lines3 lines, not 1: $(cat "$workdir/nope.out")"
grep -q '"type":"err"' "$workdir/nope.out" || fail "malformed-command reply is not a type:err: $(cat "$workdir/nope.out")"
grep -q '"tier":"privileged"' "$workdir/nope.out" || fail "malformed-command reply has no tier: $(cat "$workdir/nope.out")"
echo "ipc-tiers-test: malformed command — $(cat "$workdir/nope.out")"

# ── Case 4: --socket <bare name> resolves under $XDG_RUNTIME_DIR ──
status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc.sock get-status > "$workdir/socket-bare.out" || status=$?
[[ "$status" -eq 0 ]] || fail "--socket swc.sock exited $status, expected 0: $(cat "$workdir/socket-bare.out")"
grep -q '"tier":"privileged"' "$workdir/socket-bare.out" \
    || fail "--socket swc.sock reply has no tier: $(cat "$workdir/socket-bare.out")"
echo "ipc-tiers-test: --socket swc.sock — $(cat "$workdir/socket-bare.out")"

# ── Case 5: --socket <absolute path> is used as given ──
status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket "$runtime_dir/swc.sock" get-status > "$workdir/socket-abs.out" || status=$?
[[ "$status" -eq 0 ]] || fail "--socket \$runtime_dir/swc.sock exited $status, expected 0: $(cat "$workdir/socket-abs.out")"
grep -q '"tier":"privileged"' "$workdir/socket-abs.out" \
    || fail "--socket <absolute path> reply has no tier: $(cat "$workdir/socket-abs.out")"
echo "ipc-tiers-test: --socket \$runtime_dir/swc.sock — $(cat "$workdir/socket-abs.out")"

# ── Case 6: --socket naming a socket that doesn't exist fails to connect ──
status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket missing.sock get-status > "$workdir/socket-missing.out" 2>&1 || status=$?
[[ "$status" -eq 1 ]] || fail "--socket missing.sock exited $status, expected 1: $(cat "$workdir/socket-missing.out")"
grep -q "cannot connect to $runtime_dir/missing.sock" "$workdir/socket-missing.out" \
    || fail "--socket missing.sock stderr does not name the resolved path: $(cat "$workdir/socket-missing.out")"
echo "ipc-tiers-test: --socket missing.sock — exit 1, $(cat "$workdir/socket-missing.out")"

# ── Case 7: an err reply exits 1 via parseEnvelope, not a substring match ──
status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" layout set-master-ratio abc > "$workdir/bad-ratio.out" 2>&1 || status=$?
[[ "$status" -eq 1 ]] || fail "layout set-master-ratio abc exited $status, expected 1: $(cat "$workdir/bad-ratio.out")"
grep -q '"type":"err"' "$workdir/bad-ratio.out" \
    || fail "layout set-master-ratio abc reply is not type:err: $(cat "$workdir/bad-ratio.out")"
echo "ipc-tiers-test: layout set-master-ratio abc — exit 1, $(cat "$workdir/bad-ratio.out")"

# ── Case 8: all three socket files exist, mode 600 (umask 022 is ambient) ──
for f in swc.sock swc-ctl.sock swc-ro.sock; do
    [[ -S "$runtime_dir/$f" ]] || fail "$f does not exist"
    mode=$(stat -c %a "$runtime_dir/$f")
    [[ "$mode" == "600" ]] || fail "$f mode is $mode, not 600 (umask was 022)"
done
echo "ipc-tiers-test: all three sockets exist, mode 600"

# ── Case 9: spawn (Privileged) is denied on swc-ro.sock ──
status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ro.sock spawn touch "$workdir/ro" > "$workdir/ro-spawn.out" || status=$?
[[ "$status" -eq 1 ]] || fail "spawn on swc-ro.sock exited $status, expected 1: $(cat "$workdir/ro-spawn.out")"
grep -q '"type":"denied"' "$workdir/ro-spawn.out" || fail "spawn on swc-ro.sock reply is not type:denied: $(cat "$workdir/ro-spawn.out")"
grep -q '"command":"spawn"' "$workdir/ro-spawn.out" || fail "spawn on swc-ro.sock reply has no command: $(cat "$workdir/ro-spawn.out")"
grep -q '"required":"privileged"' "$workdir/ro-spawn.out" || fail "spawn on swc-ro.sock reply has no required: $(cat "$workdir/ro-spawn.out")"
grep -q '"tier":"observe"' "$workdir/ro-spawn.out" || fail "spawn on swc-ro.sock reply has no tier: $(cat "$workdir/ro-spawn.out")"
sleep 1
[[ -e "$workdir/ro" ]] && fail "spawn on swc-ro.sock was denied but $workdir/ro exists"
echo "ipc-tiers-test: spawn denied on swc-ro.sock — $(cat "$workdir/ro-spawn.out")"

# ── Case 10: spawn (Privileged) is denied on swc-ctl.sock ──
status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ctl.sock spawn touch "$workdir/ctl" > "$workdir/ctl-spawn.out" || status=$?
[[ "$status" -eq 1 ]] || fail "spawn on swc-ctl.sock exited $status, expected 1: $(cat "$workdir/ctl-spawn.out")"
grep -q '"type":"denied"' "$workdir/ctl-spawn.out" || fail "spawn on swc-ctl.sock reply is not type:denied: $(cat "$workdir/ctl-spawn.out")"
grep -q '"tier":"control"' "$workdir/ctl-spawn.out" || fail "spawn on swc-ctl.sock reply has no tier: $(cat "$workdir/ctl-spawn.out")"
sleep 1
[[ -e "$workdir/ctl" ]] && fail "spawn on swc-ctl.sock was denied but $workdir/ctl exists"
echo "ipc-tiers-test: spawn denied on swc-ctl.sock — $(cat "$workdir/ctl-spawn.out")"

# ── Case 11: spawn (Privileged) is admitted on swc.sock ──
status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc.sock spawn touch "$workdir/priv" > "$workdir/priv-spawn.out" || status=$?
[[ "$status" -eq 0 ]] || fail "spawn on swc.sock exited $status, expected 0: $(cat "$workdir/priv-spawn.out")"
grep -q '"type":"ok"' "$workdir/priv-spawn.out" || fail "spawn on swc.sock reply is not type:ok: $(cat "$workdir/priv-spawn.out")"
for _ in $(seq 1 20); do
    [[ -e "$workdir/priv" ]] && break
    sleep 0.1
done
[[ -e "$workdir/priv" ]] || fail "spawn on swc.sock was admitted but $workdir/priv never appeared within 2s"
echo "ipc-tiers-test: spawn admitted on swc.sock — $(cat "$workdir/priv-spawn.out")"

# ── Case 12: switch-workspace (Control) denied on swc-ro.sock, admitted on swc-ctl.sock ──
status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ro.sock switch-workspace 2 > "$workdir/ro-switch.out" || status=$?
[[ "$status" -eq 1 ]] || fail "switch-workspace on swc-ro.sock exited $status, expected 1: $(cat "$workdir/ro-switch.out")"
grep -q '"required":"control"' "$workdir/ro-switch.out" || fail "switch-workspace on swc-ro.sock reply has no required: $(cat "$workdir/ro-switch.out")"
echo "ipc-tiers-test: switch-workspace denied on swc-ro.sock — $(cat "$workdir/ro-switch.out")"

status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ctl.sock switch-workspace 2 > "$workdir/ctl-switch.out" || status=$?
[[ "$status" -eq 0 ]] || fail "switch-workspace on swc-ctl.sock exited $status, expected 0: $(cat "$workdir/ctl-switch.out")"
echo "ipc-tiers-test: switch-workspace admitted on swc-ctl.sock — $(cat "$workdir/ctl-switch.out")"

# ── Case 13: subscribe on swc-ro.sock — first frame and a pushed frame both tier observe ──
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ro.sock subscribe > "$workdir/ro-frames.txt" &
subscriber_pid=$!
sleep 0.5
[[ -s "$workdir/ro-frames.txt" ]] || fail "swc-ro.sock subscriber got no first frame"
sed -n '1p' "$workdir/ro-frames.txt" | grep -q '"type":"status"' \
    || fail "swc-ro.sock subscribe's first frame is not type:status: $(sed -n '1p' "$workdir/ro-frames.txt")"
sed -n '1p' "$workdir/ro-frames.txt" | grep -q '"tier":"observe"' \
    || fail "swc-ro.sock subscribe's first frame has no tier: $(sed -n '1p' "$workdir/ro-frames.txt")"

XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ctl.sock switch-workspace 3 > /dev/null
sleep 1
lines=$(wc -l < "$workdir/ro-frames.txt")
[[ "$lines" -eq 2 ]] || fail "ro-frames.txt has $lines lines after one workspace switch, expected 2"
sed -n '2p' "$workdir/ro-frames.txt" | grep -q '"activeWorkspace":3' \
    || fail "line 2 does not report activeWorkspace 3: $(sed -n '2p' "$workdir/ro-frames.txt")"
sed -n '2p' "$workdir/ro-frames.txt" | grep -q '"tier":"observe"' \
    || fail "pushed frame on swc-ro.sock has no tier: $(sed -n '2p' "$workdir/ro-frames.txt")"
echo "ipc-tiers-test: subscribe on swc-ro.sock, both frames tier observe — $(sed -n '2p' "$workdir/ro-frames.txt")"

kill "$subscriber_pid" 2>/dev/null || true
wait "$subscriber_pid" 2>/dev/null || true
subscriber_pid=""

# ── Case 14: the compositor log has one listening line per socket, each tier ──
for tier in privileged control observe; do
    grep -q "\[ipc\] listening on .* tier=$tier" "$log" \
        || fail "compositor log has no listening line for tier=$tier"
done
echo "ipc-tiers-test: compositor log has a listening line for each tier"

# ── Case 15: a Control reload does not apply the overrides' idle timeout ──
printf '{"idle":{"timeoutSeconds":0}}\n' > "$overrides"
chmod 600 "$overrides"
status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ctl.sock reload-config > "$workdir/ctl-reload.out" || status=$?
[[ "$status" -eq 1 ]] || fail "reload-config on swc-ctl.sock exited $status, expected 1: $(cat "$workdir/ctl-reload.out")"
grep -qF 'idle.timeoutSeconds (needs privileged)' "$workdir/ctl-reload.out" \
    || fail "reload-config on swc-ctl.sock reply does not name the refused key: $(cat "$workdir/ctl-reload.out")"
sleep 0.5
alarms=$(grep -cE '\[ipc\] ALARM kind=ipc-denied socket=swc-ctl\.sock granted=control pid=[0-9]+ cmd=reload-config required=privileged' "$log" || true)
[[ "$alarms" -eq 1 ]] || fail "$alarms reload-config ipc-denied ALARM lines on swc-ctl.sock, expected 1"
grep -q 'reload-config: idle.timeoutSeconds' "$log" && fail "a Control reload logged an idle.timeoutSeconds change"
echo "ipc-tiers-test: reload-config on swc-ctl.sock refused the overrides' idle timeout — $(cat "$workdir/ctl-reload.out")"

status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" reload-config > "$workdir/priv-reload.out" || status=$?
grep -qF 'needs privileged' "$workdir/priv-reload.out" \
    && fail "reload-config on swc.sock refused a key: $(cat "$workdir/priv-reload.out")"
grep -qF '[compositor] reload-config: idle.timeoutSeconds 300 s → off' "$log" \
    || fail "reload-config on swc.sock did not apply the overrides' idle timeout (status $status: $(cat "$workdir/priv-reload.out"))"
echo "ipc-tiers-test: reload-config on swc.sock applied it — $(grep -F 'reload-config: idle.timeoutSeconds' "$log")"

echo "ipc-tiers-test: PASS — get-status, subscribe (first + pushed frame), a parse error, --socket (bare/absolute/missing), an err reply's exit status, the three tier sockets' modes, spawn/switch-workspace authorization per tier, the per-socket listening log lines, and a Control reload-config refusing the overrides' idle timeout all check out"
