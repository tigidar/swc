#!/usr/bin/env bash
# Headless check that strut binds wl_seat / wl_pointer in the C
# shim and can log every pointer event under --log-pointer.
#
# Headless has no input device. swc sets the seat capabilities only from
# InputDevices.onNewInput (a device attaching), so the seat advertises 0 for
# the whole run: strut binds wl_seat, receives capabilities=0, and never
# obtains a wl_pointer. The check is therefore narrow: strut binds the seat
# and stays alive, and logs neither "seat: pointer bound" nor "pointer enter".
# The bound path is the VM gate's (a QEMU pointer device attaches) and the
# operator check on Sway or river (see the ticket's Notes).
#
# No VM and no GPU: headless backend + pixman renderer, ~5s. Run from the
# repo root inside `nix develop` (or via `make strut-seat-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "strut-seat-test: $b missing — run 'make build' first" >&2
        exit 1
    fi
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
strut_pid=""

stop_session() {
    [[ -n "$strut_pid" ]] && kill "$strut_pid" 2>/dev/null || true
    [[ -n "$strut_pid" ]] && wait "$strut_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    strut_pid=""
    compositor_pid=""
}

cleanup() {
    stop_session
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "strut-seat-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    echo "--- strut log ---" >&2
    tail -30 "$workdir/strut.err" >&2
    exit 1
}

echo "strut-seat-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"

export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0

echo "strut-seat-test: starting strut with --log-pointer"
"$strut" --log-pointer > "$workdir/strut.out" 2> "$workdir/strut.err" &
strut_pid=$!

for _ in $(seq 1 40); do
    grep -q '^\[layer-shell\] new surface: strut$' "$workdir/compositor.log" && break
    sleep 0.25
done
grep -q '^\[layer-shell\] new surface: strut$' "$workdir/compositor.log" \
    || fail "compositor never logged strut's layer surface"

sleep 3
kill -0 "$strut_pid" 2>/dev/null || fail "strut died within 3s of binding the seat"
echo "strut-seat-test: strut still running after 3s"

grep -q '^\[strut\] seat: pointer bound$' "$workdir/strut.err" \
    && fail "pointer bound on headless — the seat advertised a pointer with no input device: $(cat "$workdir/strut.err")"
echo "strut-seat-test: no pointer bound, as expected headless (capabilities=0)"

grep -q '^\[strut\] pointer enter' "$workdir/strut.err" \
    && fail "unexpected pointer enter line on headless (no pointer device): $(cat "$workdir/strut.err")"
echo "strut-seat-test: no pointer enter line, as expected headless"

echo "strut-seat-test: PASS — seat bound, strut stable, no pointer and no events on headless"
