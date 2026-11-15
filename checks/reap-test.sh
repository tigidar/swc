#!/usr/bin/env bash
# Headless check that spawned clients never stay <defunct>.
#
# Spawns `true` five times through IPC `spawn`, then asserts no child of the
# compositor is in state Z. A `sleep` spawn must not be the compositor's child
# at all (double fork: re-parented away from swc).
#
# Headless backend + pixman, private XDG_RUNTIME_DIR. Run from the repo root
# inside `nix develop` after `make build`.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "reap-test: $b missing — run 'make build' first" >&2; exit 1; }
done

runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
log="$runtime_dir/compositor.log"
compositor_pid=""

cleanup() {
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    rm -rf "$runtime_dir"
}
trap cleanup EXIT

XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/swc.sock" ]] || { echo "reap-test: FAIL — no IPC socket" >&2; tail -20 "$log" >&2; exit 1; }

for _ in 1 2 3 4 5; do
    XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" spawn true > /dev/null
done
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" spawn sleep 5 > /dev/null
sleep 1

spawned=$(grep -c "spawning process" "$log" || true)
children=$(ps -o pid=,stat=,comm= --ppid "$compositor_pid" || true)
echo "reap-test: compositor pid $compositor_pid, spawns logged: $spawned"
echo "reap-test: children of the compositor:"
echo "${children:-  (none)}"

if [[ "$spawned" -ne 6 ]]; then
    echo "reap-test: FAIL — expected 6 spawns in the log, saw $spawned" >&2; exit 1
fi
if ps -o stat= --ppid "$compositor_pid" | grep -q Z; then
    echo "reap-test: FAIL — zombie child of the compositor" >&2; exit 1
fi
if ps -o comm= --ppid "$compositor_pid" | grep -qx sleep; then
    echo "reap-test: FAIL — spawned client is still the compositor's child" >&2; exit 1
fi
if ! pgrep -x sleep -P 1 >/dev/null && ! pgrep -f "^sleep 5$" >/dev/null; then
    echo "reap-test: FAIL — spawned sleep never ran" >&2; exit 1
fi
echo "reap-test: PASS — 6 spawns, no Z child, client not parented to swc"
