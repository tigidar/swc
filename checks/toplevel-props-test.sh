#!/usr/bin/env bash
# Headless check that swc records a toplevel's app id at map time and follows
# title / app id changes after the map.
#
# checks/toplevel-props-client.c sets title `props-a` and app id `props-app-a`
# before its first commit, maps, and 1 s later sets `props-b` / `props-app-b`.
# `swcmsg list-windows` must show each pair in turn. Before the fix the app id
# was always "" and the title stayed at the first one — so window rules never
# matched and a client could not retitle its window.
#
# No VM and no GPU: headless backend + pixman renderer, a few seconds. Run from
# the repo root inside `nix develop` (or via `make toplevel-props-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "toplevel-props-test: $b missing — run 'make build' first" >&2; exit 1; }
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
log="$workdir/compositor.log"
compositor_pid=""
client_pid=""

cleanup() {
    [[ -n "$client_pid" ]] && kill "$client_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "toplevel-props-test: FAIL — $*" >&2
    echo "--- client stderr ---" >&2
    cat "$workdir/client.err" >&2 2>/dev/null || true
    echo "--- compositor log ---" >&2
    tail -30 "$log" >&2
    exit 1
}

# Wait up to $2 quarter-seconds for line $1 in the client's stdout.
wait_client() {
    for _ in $(seq 1 "$2"); do
        grep -qx "$1" "$workdir/client.out" 2>/dev/null && return 0
        kill -0 "$client_pid" 2>/dev/null || fail "client exited before printing $1"
        sleep 0.05
    done
    fail "client never printed $1"
}

list_windows() {
    XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" list-windows
}

echo "toplevel-props-test: building the probe client"
cc -o "$workdir/toplevel-props-client" \
    checks/toplevel-props-client.c \
    strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
    -Istrutlib/resources/scala-native/protocols \
    $(pkg-config --cflags --libs wayland-client)

echo "toplevel-props-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"
[[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created the IPC socket"

XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 \
    "$workdir/toplevel-props-client" > "$workdir/client.out" 2> "$workdir/client.err" &
client_pid=$!

# The client changes its props 1 s after MAPPED: read the first pair inside that window.
wait_client MAPPED 200
before="$(list_windows)"
echo "toplevel-props-test: before: $before"
grep -q '"title":"props-a"' <<< "$before" || fail "title props-a missing before the change"
grep -q '"appId":"props-app-a"' <<< "$before" || fail "appId props-app-a missing at map time"

wait_client CHANGED 100
after=""
for _ in $(seq 1 40); do
    after="$(list_windows)"
    grep -q '"title":"props-b"' <<< "$after" && grep -q '"appId":"props-app-b"' <<< "$after" && break
    sleep 0.1
done
echo "toplevel-props-test: after:  $after"
grep -q '"title":"props-b"' <<< "$after" || fail "title props-b missing after the change"
grep -q '"appId":"props-app-b"' <<< "$after" || fail "appId props-app-b missing after the change"

echo "toplevel-props-test: PASS"
