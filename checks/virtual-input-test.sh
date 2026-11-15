#!/usr/bin/env bash
# Headless check that SWC_VIRTUAL_INPUT=1 lets a client be driven by wtype and
# wlrctl.
#
# The headless backend has no input devices, so without the virtual-keyboard
# and virtual-pointer managers nothing ever reaches a client's wl_keyboard or
# wl_pointer. Run 1 starts swc with SWC_VIRTUAL_INPUT=1, maps
# checks/virtual-input-client.c and expects `wtype abc` to arrive as
# KEY 0x61/0x62/0x63 and `wlrctl pointer move 20 20` + `click left` as
# BUTTON 272 1 / BUTTON 272 0. Run 2 starts swc without the variable and expects
# neither global in the registry — any client could inject input, so they are
# off by default.
#
# wtype/wlrctl come from PATH, else from `nix shell nixpkgs#wtype nixpkgs#wlrctl`.
# No VM and no GPU: headless backend + pixman renderer. Run from the repo root
# inside `nix develop` (or via `make virtual-input-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
if [[ ! -x "$binary" ]]; then
    echo "virtual-input-test: $binary missing — run 'make build' first" >&2
    exit 1
fi

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
client_pid=""

stop_all() {
    [[ -n "$client_pid" ]] && kill "$client_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$client_pid" ]] && wait "$client_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    client_pid=""
    compositor_pid=""
}
cleanup() {
    stop_all
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "virtual-input-test: FAIL — $1" >&2
    if [[ -f "$workdir/client.out" ]]; then
        echo "--- client stdout ---" >&2
        cat "$workdir/client.out" >&2
    fi
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2 || true
    exit 1
}

wtype_bin="$(command -v wtype || true)"
wlrctl_bin="$(command -v wlrctl || true)"
if [[ -z "$wtype_bin" || -z "$wlrctl_bin" ]]; then
    echo "virtual-input-test: wtype/wlrctl not on PATH — taking them from nixpkgs"
    tools="$(nix shell nixpkgs#wtype nixpkgs#wlrctl --command sh -c 'command -v wtype; command -v wlrctl')"
    wtype_bin="$(sed -n 1p <<<"$tools")"
    wlrctl_bin="$(sed -n 2p <<<"$tools")"
fi
[[ -x "$wtype_bin" && -x "$wlrctl_bin" ]] || fail "wtype or wlrctl unavailable"

echo "virtual-input-test: building the probe client"
cc -o "$workdir/virtual-input-client" \
    checks/virtual-input-client.c \
    strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
    -Istrutlib/resources/scala-native/protocols \
    $(pkg-config --cflags --libs wayland-client xkbcommon)

# start_compositor <extra env...>
start_compositor() {
    rm -f "$runtime_dir"/wayland-0*
    env XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error "$@" \
        "$binary" > "$workdir/compositor.log" 2>&1 &
    compositor_pid=$!
    for _ in $(seq 1 60); do
        [[ -S "$runtime_dir/wayland-0" ]] && return 0
        sleep 0.25
    done
    fail "compositor never created a Wayland socket"
}

# wait_for <regex> — up to 10 s for a line in the client's stdout
wait_for() {
    for _ in $(seq 1 40); do
        grep -qE "$1" "$workdir/client.out" 2>/dev/null && return 0
        sleep 0.25
    done
    fail "client never printed '$1'"
}

as_client() {
    XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 "$@"
}

# ── Run 1: SWC_VIRTUAL_INPUT=1 ────────────────────────────────────────
echo "virtual-input-test: run 1 — SWC_VIRTUAL_INPUT=1"
start_compositor SWC_VIRTUAL_INPUT=1

as_client "$workdir/virtual-input-client" > "$workdir/client.out" 2> "$workdir/client.err" &
client_pid=$!
wait_for '^MAPPED'

for iface in zwp_virtual_keyboard_manager_v1 zwlr_virtual_pointer_manager_v1; do
    grep -q "^GLOBAL $iface$" "$workdir/client.out" || fail "$iface not advertised with SWC_VIRTUAL_INPUT=1"
done

as_client "$wtype_bin" abc || fail "wtype abc exited $?"
wait_for '^KEY 0x63$'
keys="$(grep '^KEY ' "$workdir/client.out" | tr '\n' ' ')"
[[ "$keys" == "KEY 0x61 KEY 0x62 KEY 0x63 " ]] || fail "expected KEY 0x61 KEY 0x62 KEY 0x63, got: $keys"
grep -q '^KEYBOARD_ENTER$' "$workdir/client.out" || fail "keys arrived without wl_keyboard.enter"

as_client "$wlrctl_bin" pointer move 20 20 || fail "wlrctl pointer move exited $?"
wait_for '^POINTER_ENTER'
as_client "$wlrctl_bin" pointer click left || fail "wlrctl pointer click exited $?"
wait_for '^BUTTON 272 0$'
buttons="$(grep '^BUTTON ' "$workdir/client.out" | tr '\n' ' ')"
[[ "$buttons" == "BUTTON 272 1 BUTTON 272 0 " ]] || fail "expected BUTTON 272 1 BUTTON 272 0, got: $buttons"

# wtype's keyboard is gone again; swc must survive the next client's focus.
kill -0 "$compositor_pid" 2>/dev/null || fail "compositor died after the virtual devices went away"
grep -q "keyboard gone: kb=" "$workdir/compositor.log" || fail "compositor never dropped wtype's keyboard"
echo "virtual-input-test: run 1 ok — $keys/ $buttons"
stop_all

# ── Run 2: default, no virtual input ──────────────────────────────────
echo "virtual-input-test: run 2 — SWC_VIRTUAL_INPUT unset"
start_compositor
as_client "$workdir/virtual-input-client" --registry > "$workdir/client.out" 2> "$workdir/client.err" \
    || fail "registry listing exited $?"
grep -q '^GLOBAL wl_seat$' "$workdir/client.out" || fail "registry listing is empty"
for iface in zwp_virtual_keyboard_manager_v1 zwlr_virtual_pointer_manager_v1; do
    if grep -q "^GLOBAL $iface$" "$workdir/client.out"; then
        fail "$iface advertised without SWC_VIRTUAL_INPUT"
    fi
done
echo "virtual-input-test: run 2 ok — both globals absent"
stop_all

echo "virtual-input-test: PASS"
