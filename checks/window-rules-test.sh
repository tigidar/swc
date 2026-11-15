#!/usr/bin/env bash
# Headless check that `windowRules` is sourced from
# /etc/swc/config.json ($SWC_CONFIG) and that `follow` switches the target
# output to the rule's workspace on map.
#
# Run 1: {"appIdPattern":"^rules-client$","workspace":2,"follow":true} — the
# client (checks/toplevel-props-client.c, app id "rules-client") lands on
# workspace 2 and `follow` switches the output to it: `get-status` reports
# workspace 2 active.
# Run 2: the same rule without `follow` — the window still matches (it is on
# workspace 2, confirmed via `list-windows` + `get-status`'s
# occupiedWorkspaces) but the active workspace stays 1 (today's HideWindow
# behaviour, unchanged).
#
# No VM and no GPU: headless backend + pixman renderer. Run from the repo
# root inside `nix develop` (or via `make window-rules-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "window-rules-test: $b missing — run 'make build' first" >&2; exit 1; }
done

workdir="$(mktemp -d)"
runtime_dir=""
log=""
compositor_pid=""
client_pid=""

cleanup() {
    [[ -n "$client_pid" ]] && kill "$client_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir"
}
trap cleanup EXIT

fail() {
    echo "window-rules-test: FAIL — $*" >&2
    [[ -n "$log" ]] && { echo "--- compositor log ---" >&2; tail -30 "$log" >&2; }
    exit 1
}

echo "window-rules-test: building the probe client"
cc -o "$workdir/rules-client" \
    checks/toplevel-props-client.c \
    strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
    -Istrutlib/resources/scala-native/protocols \
    $(pkg-config --cflags --libs wayland-client)

start_compositor() {
    runtime_dir="$(mktemp -d)"
    chmod 700 "$runtime_dir"
    log="$runtime_dir/compositor.log"
    SWC_CONFIG="$1" XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
        "$binary" > "$log" 2>&1 &
    compositor_pid=$!
    for _ in $(seq 1 60); do
        [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && return 0
        sleep 0.25
    done
    fail "compositor never created its sockets (SWC_CONFIG=$1)"
}

stop_compositor() {
    [[ -n "$client_pid" ]] && { kill "$client_pid" 2>/dev/null || true; wait "$client_pid" 2>/dev/null || true; client_pid=""; }
    kill "$compositor_pid" 2>/dev/null || true
    wait "$compositor_pid" 2>/dev/null || true
    compositor_pid=""
}

start_client() {
    XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 \
        "$workdir/rules-client" rules-client > "$workdir/client.out" 2> "$workdir/client.err" &
    client_pid=$!
    for _ in $(seq 1 200); do
        grep -qx MAPPED "$workdir/client.out" 2>/dev/null && return 0
        kill -0 "$client_pid" 2>/dev/null || fail "client exited before printing MAPPED: $(cat "$workdir/client.err")"
        sleep 0.05
    done
    fail "client never printed MAPPED"
}

# ── Run 1: follow — the target output switches to workspace 2 ──────────
cfg1="$workdir/follow.json"
printf '{"windowRules":[{"appIdPattern":"^rules-client$","workspace":2,"follow":true}]}' > "$cfg1"
start_compositor "$cfg1"
grep -q 'config: windowRules 1 entries' "$log" || fail "windowRules not read from config: $(tail -5 "$log")"
start_client

windows="$(XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" list-windows)"
grep -q '"appId":"rules-client"' <<< "$windows" || fail "rules-client window missing: $windows"
grep -q '"mapped":true' <<< "$windows" || fail "rules-client window not mapped: $windows"

status="$(XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" get-status)"
grep -q '"activeWorkspace":2' <<< "$status" || fail "follow did not switch to workspace 2: $status"
echo "window-rules-test: follow=true — rules-client mapped, workspace 2 active"

stop_compositor

# ── Run 2: no follow — the window matches but workspace 1 stays active ──
cfg2="$workdir/nofollow.json"
printf '{"windowRules":[{"appIdPattern":"^rules-client$","workspace":2}]}' > "$cfg2"
start_compositor "$cfg2"
start_client

windows2="$(XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" list-windows)"
grep -q '"appId":"rules-client"' <<< "$windows2" || fail "rules-client window missing (no follow): $windows2"
grep -q '"mapped":true' <<< "$windows2" || fail "rules-client window not mapped (no follow): $windows2"

status2="$(XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" get-status)"
grep -q '"activeWorkspace":1' <<< "$status2" || fail "workspace 1 is not active without follow: $status2"
grep -q '"occupiedWorkspaces":\[2\]' <<< "$status2" || fail "workspace 2 is not occupied without follow: $status2"
echo "window-rules-test: follow absent — rules-client mapped on workspace 2, workspace 1 stays active"

stop_compositor
echo "window-rules-test: PASS"
