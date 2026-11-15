#!/usr/bin/env bash
# Headless end-to-end check that xdg_popups actually map.
#
# Runs the compositor on the headless backend and drives it with
# checks/popup-client.c, which creates a toplevel and then a popup and reports
# whether the compositor answers the popup's initial commit with a configure.
# Without that configure the client may never attach a buffer, so the popup is
# in the scene graph but invisible — "right-click does nothing". That failure is
# invisible to `make build` and to the pure JVM suite, which is how it survived
# a first fix.
#
# No VM and no GPU: headless backend + pixman renderer, ~10s. Run from the repo
# root inside `nix develop` (or via `make popup-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
if [[ ! -x "$binary" ]]; then
    echo "popup-test: $binary missing — run 'make build' first" >&2
    exit 1
fi

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""

cleanup() {
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

echo "popup-test: building the probe client"
cc -o "$workdir/popup-client" \
    checks/popup-client.c \
    strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
    -Istrutlib/resources/scala-native/protocols \
    $(pkg-config --cflags --libs wayland-client)

# SWC_HEADLESS_OUTPUTS is swc's own switch (it never reads WLR_BACKENDS) and it
# adds a real 1920x1080 virtual output — which the unconstrain case needs, since
# there is nothing to pull a popup back onto without one.
echo "popup-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
if [[ ! -S "$runtime_dir/wayland-0" ]]; then
    echo "popup-test: FAIL — compositor never created a Wayland socket" >&2
    tail -20 "$workdir/compositor.log" >&2
    exit 1
fi

status=0
XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 \
    "$workdir/popup-client" > "$workdir/client.out" 2>"$workdir/client.err" || status=$?
cat "$workdir/client.err" >&2

if [[ $status -ne 0 ]]; then
    echo "popup-test: FAIL — see the client diagnostic above" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    exit 1
fi

for marker in POPUP_OK UNCONSTRAIN_OK; do
    if ! grep -q "^$marker$" "$workdir/client.out"; then
        echo "popup-test: FAIL — client exited 0 without reporting $marker" >&2
        exit 1
    fi
done

# The client proves the client side; this proves the compositor saw it map.
if ! grep -q "popup mapped" "$workdir/compositor.log"; then
    echo "popup-test: FAIL — client reported success but compositor logged no mapped popup" >&2
    tail -30 "$workdir/compositor.log" >&2
    exit 1
fi

echo "popup-test: PASS — popup configured, buffer attached, surface mapped, off-screen anchor pulled back"
