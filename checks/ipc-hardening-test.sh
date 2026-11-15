#!/usr/bin/env bash
# Headless check for the IPC socket hardening — mode, peer uid
# defence in depth, and the readLine desync.
#
# Three cases, headless backend + pixman, no VM: (1) the socket file is
# mode 600 regardless of ambient umask; (2) a raw client
# (checks/ipc-raw-client.c) sends an overlong line (5000 'x' bytes, no
# newline) immediately followed by a second, well-formed command on the
# same connection — before the fix, readLine truncated at 4095 bytes and
# left the rest of the first line (plus the second command) to be parsed as
# the next command; now the overlong line must drain to its own newline,
# produce exactly one `{"type":"err",...}` reply, and close the connection
# without ever answering the second command; (3) a fresh `swcmsg get-status`
# on a new connection still gets a normal `{"type":"status",...}` reply, and
# the compositor's open-fd count has not grown — the rejected overlong
# connection left nothing behind.
#
# Peer-uid rejection (SO_PEERCRED) is not exercised here: it only rejects a
# different uid, which a single-user check has no way to become.
#
# No VM and no GPU: headless backend + pixman renderer, ~10s. Run from the
# repo root inside `nix develop` (or via `make ipc-hardening-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "ipc-hardening-test: $b missing — run 'make build' first" >&2; exit 1; }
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
    echo "ipc-hardening-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    exit 1
}

echo "ipc-hardening-test: building the probe client"
cc -o "$workdir/ipc-raw-client" checks/ipc-raw-client.c

# A permissive ambient umask: the hardening must not rely on it.
umask 022

echo "ipc-hardening-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created the IPC socket"

# ── Case 1: socket mode is 600 regardless of the ambient umask ──
mode=$(stat -c %a "$runtime_dir/swc.sock")
[[ "$mode" == "600" ]] || fail "socket mode is $mode, not 600 (umask was 022)"
echo "ipc-hardening-test: socket mode $mode"

# ── Case 2: overlong line desync — one error reply, no leaked second command ──
fd_count() { ls "/proc/$compositor_pid/fd" | wc -l; }
fds_before=$(fd_count)

printf 'x%.0s' $(seq 1 5000) > "$workdir/overlong.in"
{ cat "$workdir/overlong.in"; printf '\n{"cmd":"get-status"}\n'; } \
    | "$workdir/ipc-raw-client" "$runtime_dir/swc.sock" > "$workdir/overlong.out"

lines=$(wc -l < "$workdir/overlong.out")
[[ "$lines" -eq 1 ]] || fail "overlong-line reply is $lines lines, not 1: $(cat "$workdir/overlong.out")"
grep -q '"type":"err"' "$workdir/overlong.out" || fail "overlong-line reply is not a type:err: $(cat "$workdir/overlong.out")"
echo "ipc-hardening-test: overlong line — $(cat "$workdir/overlong.out")"

sleep 0.5
fds_after=$(fd_count)
[[ "$fds_after" -le "$fds_before" ]] \
    || fail "compositor fd count grew from $fds_before to $fds_after after the rejected overlong connection"

# ── Case 3: the connection after it is unaffected — no state left over ──
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" get-status > "$workdir/status.out" 2>&1
grep -q '"type":"status"' "$workdir/status.out" || fail "swcmsg get-status after the overlong line: $(cat "$workdir/status.out")"
echo "ipc-hardening-test: post-overlong get-status — $(cat "$workdir/status.out")"

echo "ipc-hardening-test: PASS — socket mode 600, overlong line drained with one error reply, no leaked fd, next command unaffected"
