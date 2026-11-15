#!/usr/bin/env bash
# A workspace number outside 1-9 from a client or a config file
# never reaches WorkspaceId.apply's require inside a shell callback.
#
# Against a headless compositor's own swc-ctl.sock (Control tier, its own
# XDG_RUNTIME_DIR from mktemp -d — never the session's socket):
# (1) `switch-workspace 0` gets an `err` reply naming the range, rc 1;
# (2) `move-to-workspace 10` the same; (3) a raw client's
# `{"cmd":"switch-workspace","workspace":-1}` the same, no swcmsg needed;
# (4) the compositor still answers `get-status` on activeWorkspace 1 and the
# process is alive; (5) `swcmsg check-config` on a windowRules entry with
# `"workspace": 10` exits 1 naming the entry, and on `"workspace": 9` exits 0.
#
# Before the fix (measured 2026-11-14 at 9d1e297f7): (1) left the client
# with an empty reply and the compositor exited 1 on an uncaught
# IllegalArgumentException from IpcServer.runLine.
#
# No VM and no GPU: headless backend + pixman renderer. Run from the repo
# root inside `nix develop` (or via `make workspace-range-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "workspace-range-test: $b missing — run 'make build' first" >&2; exit 1; }
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
log="$runtime_dir/compositor.log"
ctl="$runtime_dir/swc-ctl.sock"
compositor_pid=""

cleanup() {
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "workspace-range-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$log" >&2
    exit 1
}

cc -o "$workdir/ipc-raw-client" checks/ipc-raw-client.c

echo "workspace-range-test: starting compositor (headless, pixman, 1 virtual output)"
SWC_CONFIG="$workdir/none.json" SWC_OVERRIDES="$workdir/none-overrides.json" \
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/swc-ro.sock" ]] && break
    sleep 0.25
done
[[ -S "$ctl" ]] || fail "compositor never created swc-ctl.sock"

# expect_err <label> <n> <command...>: rc 1, an err reply naming the range.
expect_err() {
    local label="$1" n="$2"; shift 2
    local rc=0
    XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket "$ctl" "$@" > "$workdir/out" 2>&1 || rc=$?
    [[ "$rc" -eq 1 ]] || fail "$label: rc $rc, expected 1: $(cat "$workdir/out")"
    grep -q '"type":"err"' "$workdir/out" || fail "$label: no err reply: $(cat "$workdir/out")"
    grep -q "workspace must be 1-9, got $n" "$workdir/out" || fail "$label: reply does not name the range: $(cat "$workdir/out")"
    kill -0 "$compositor_pid" 2>/dev/null || fail "$label: compositor exited"
    echo "workspace-range-test: $label — $(cat "$workdir/out")"
}

# ── Cases 1-2 ──
expect_err "switch-workspace 0" 0 switch-workspace 0
expect_err "move-to-workspace 10" 10 move-to-workspace 10

# ── Case 3: a raw client, no swcmsg ──
printf '{"cmd":"switch-workspace","workspace":-1}\n' | "$workdir/ipc-raw-client" "$ctl" > "$workdir/raw.out" || true
grep -q '"type":"err"' "$workdir/raw.out" || fail "raw switch-workspace -1: no err reply: $(cat "$workdir/raw.out")"
grep -q 'workspace must be 1-9, got -1' "$workdir/raw.out" || fail "raw switch-workspace -1: reply does not name the range: $(cat "$workdir/raw.out")"
echo "workspace-range-test: raw switch-workspace -1 — $(cat "$workdir/raw.out")"

# ── Case 4: still answering, state unchanged ──
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket "$ctl" get-status > "$workdir/status.out" \
    || fail "get-status after the probes failed: $(cat "$workdir/status.out")"
grep -q '"activeWorkspace":1' "$workdir/status.out" || fail "active workspace moved: $(cat "$workdir/status.out")"
kill -0 "$compositor_pid" 2>/dev/null || fail "compositor exited"
echo "workspace-range-test: get-status — $(cat "$workdir/status.out")"

# ── Case 5: check-config rejects a window rule's workspace outside 1-9 ──
printf '{"windowRules":[{"appIdPattern":"^foot$","workspace":10}]}\n' > "$workdir/bad.json"
printf '{"windowRules":[{"appIdPattern":"^foot$","workspace":9}]}\n' > "$workdir/good.json"
rc=0
"$swcmsg" check-config "$workdir/bad.json" "$workdir/no-overrides.json" > "$workdir/cc.out" 2>&1 || rc=$?
[[ "$rc" -eq 1 ]] || fail "check-config workspace 10: rc $rc, expected 1: $(cat "$workdir/cc.out")"
grep -q 'workspace 10 is outside 1-9' "$workdir/cc.out" || fail "check-config workspace 10: no range warning: $(cat "$workdir/cc.out")"
echo "workspace-range-test: check-config workspace 10 — rc 1, $(grep -o 'windowRules\[0\][^"]*' "$workdir/cc.out" | head -1)"
rc=0
"$swcmsg" check-config "$workdir/good.json" "$workdir/no-overrides.json" > "$workdir/cc.out" 2>&1 || rc=$?
[[ "$rc" -eq 0 ]] || fail "check-config workspace 9: rc $rc, expected 0: $(cat "$workdir/cc.out")"
echo "workspace-range-test: check-config workspace 9 — rc 0"

echo "workspace-range-test: PASS"
