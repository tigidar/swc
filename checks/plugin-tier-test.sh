#!/usr/bin/env bash
# Headless check of the `readonly` and `net` plugin tiers.
#
# The SDK's Thermal widget (../strut-widget-example/thermal, its
# own toolchain — hence not in `make test`) reads
# `/sys/class/thermal/thermal_zone0/temp` through a wasi:filesystem preopen;
# here the preopen is a fake sysfs, `$workdir/thermal`, so the reading is ours.
#   1. --plugin-check thermal:readonly --preopen <fake>=/sys/class/thermal
#      → exit 0, `text … "55°C" warn`; 45000 → `"45°C" fg`;
#   2. the same component :pure → exit 2, VIOLATION wasi:filesystem/preopens@0.2.0;
#   3. --preopen $XDG_RUNTIME_DIR → exit 2, `preopen refused`;
#   4. readonly without the preopen → exit 4, `init` err `no preopen /sys/class/thermal`;
#   5. net.wasm (imports wasi:sockets/tcp@0.2.0) :readonly → exit 2; :net → `tier: net ok`;
#   6. a headless panel with a readonly config entry and the preopen →
#      >= 1 `[plugin thermal] render 1 draws` within 6 s;
#   7. one `preopen <host> -> <guest> ro` line per grant: the read-only
#      perms passed to wasi_config_preopen_dir (PreopenPolicy.FsMutable).
#   8. On the *real* /sys: `--preopen /sys/devices/virtual/thermal=/sys/class/thermal`
#      reads the real `thermal_zone0/temp` and renders `"N°C"` — a safe,
#      /sys-rooted grant; the shorthand `--preopen /sys/class/thermal`
#      (host and guest both the sysfs class directory, whose `thermal_zone0`
#      is a relative symlink) fails the read with `NotPermitted` (errno 63)
#      and renders `"--°C" dim` — skipped when the host has no thermal zone.
#
# THERMAL_WASM missing → exit 77 (skip) with the SDK build command.
# Run from the repo root inside `nix develop` (or via `make plugin-tier-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

THERMAL_WASM="${THERMAL_WASM:-$(dirname "$root")/strut-widget-example/thermal/target/scala-3.8.3-RC1-wasm.4/strut-widget-example-thermal-fastopt/main.wasm}"
NET_WASM="${NET_WASM:-out/wasm-fixtures/net.wasm}"

if [[ ! -f "$THERMAL_WASM" ]]; then
    echo "plugin-tier-test: SKIP — $THERMAL_WASM missing; build it with:" >&2
    echo "  cd ../strut-widget-example && nix develop --command make build WIDGET=thermal" >&2
    exit 77
fi

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    [[ -x "$b" ]] || { echo "plugin-tier-test: $b missing — run 'make build' first" >&2; exit 1; }
done
[[ -f "$NET_WASM" ]] || { echo "plugin-tier-test: $NET_WASM missing — run 'make fixture' first" >&2; exit 1; }

workdir="$(mktemp -d)"
workdir="$(realpath "$workdir")"
runtime_dir=""
compositor_pid=""
strut_pid=""

stop_session() {
    [[ -n "$strut_pid" ]] && kill "$strut_pid" 2>/dev/null || true
    [[ -n "$strut_pid" ]] && wait "$strut_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    [[ -n "$runtime_dir" ]] && rm -rf "$runtime_dir"
    strut_pid=""; compositor_pid=""; runtime_dir=""
}
trap 'stop_session; rm -rf "$workdir"' EXIT

case=""
out=""; err=""
fail() {
    echo "plugin-tier-test: FAIL [$case] — $*" >&2
    echo "--- stdout ---" >&2; echo "$out" >&2
    echo "--- stderr ---" >&2; echo "$err" >&2
    exit 1
}

# check <case> <arg> [extra args…] → sets rc, out (stdout), err (stderr)
check() {
    case="$1"; shift
    local o e
    o="$(mktemp)"; e="$(mktemp)"
    set +e
    env -u WAYLAND_DISPLAY "$strut" --plugin-check "$@" >"$o" 2>"$e"
    rc=$?
    set -e
    out="$(cat "$o")"; err="$(cat "$e")"
    rm -f "$o" "$e"
}

has()  { grep -qxF -- "$1" <<<"$out" || fail "stdout lacks '$1'"; }
want() { [[ $rc -eq $1 ]] || fail "exit $rc, want $1"; }

sysfs="$workdir/thermal"
mkdir -p "$sysfs/thermal_zone0"
printf '55000\n' > "$sysfs/thermal_zone0/temp"
cp "$THERMAL_WASM" "$workdir/thermal.wasm"

# ── 1 + 7. readonly under the fake sysfs; the grant line carries `ro` ──
check readonly "$workdir/thermal.wasm:readonly" --preopen "$sysfs=/sys/class/thermal"
want 0
has "tier: readonly ok"
has "preopen $sysfs -> /sys/class/thermal ro"
[[ $(grep -c '^preopen ' <<<"$out") -eq 1 ]] || fail "want exactly one preopen line"
grep -qE '^  text [0-9]+,[0-9]+ "55°C" warn$' <<<"$out" || fail "no 'text … \"55°C\" warn' draw"
echo "plugin-tier-test: [readonly 55000] exit 0 — $(grep '^  text' <<<"$out" | sed 's/^ *//'); $(grep '^preopen' <<<"$out")"

printf '45000\n' > "$sysfs/thermal_zone0/temp"
check readonly-45 "$workdir/thermal.wasm:readonly" --preopen "$sysfs=/sys/class/thermal"
want 0
grep -qE '^  text [0-9]+,[0-9]+ "45°C" fg$' <<<"$out" || fail "no 'text … \"45°C\" fg' draw"
echo "plugin-tier-test: [readonly 45000] exit 0 — $(grep '^  text' <<<"$out" | sed 's/^ *//')"
printf '55000\n' > "$sysfs/thermal_zone0/temp"

# two grants → two lines, each read-only
check readonly-two "$workdir/thermal.wasm:readonly" --preopen "$sysfs=/sys/class/thermal" --preopen "$sysfs=/t2"
want 0
[[ $(grep -c '^preopen .* ro$' <<<"$out") -eq 2 ]] || fail "want two 'preopen … ro' lines"
echo "plugin-tier-test: [two grants] exit 0 — 2 'preopen … ro' lines"

# ── 2. the same component as pure ──
check pure "$workdir/thermal.wasm:pure"
want 2
grep -qE '^tier: pure VIOLATION .*wasi:filesystem/preopens@0\.2\.0' <<<"$out" || fail "no VIOLATION naming wasi:filesystem/preopens@0.2.0"
grep -qE '^(init|start)' <<<"$out" && fail "guest code ran"
echo "plugin-tier-test: [pure] exit 2 — $(grep '^tier' <<<"$out")"

# ── 3. the runtime dir is never a grant ──
rt="$(mktemp -d)"
chmod 700 "$rt"
XDG_RUNTIME_DIR="$rt" check runtime-dir "$workdir/thermal.wasm:readonly" --preopen "$rt"
rm -rf "$rt"
want 2
grep -q '^preopen refused: .*XDG_RUNTIME_DIR' <<<"$out" || fail "no 'preopen refused' line"
grep -qE '^(init|start)' <<<"$out" && fail "guest code ran"
echo "plugin-tier-test: [runtime dir] exit 2 — $(grep '^preopen refused' <<<"$out")"
# … and its parent, through a symlink (judged where realpath lands)
rt="$(mktemp -d)"
mkdir -p "$rt/user/1000"
ln -s "$rt/user" "$workdir/link"
XDG_RUNTIME_DIR="$rt/user/1000" check runtime-parent "$workdir/thermal.wasm:readonly" --preopen "$workdir/link=/x"
rm -rf "$rt" "$workdir/link"
want 2
grep -q '^preopen refused: .*contains \$XDG_RUNTIME_DIR' <<<"$out" || fail "no 'preopen refused … contains' line"
echo "plugin-tier-test: [runtime dir parent via symlink] exit 2 — $(grep '^preopen refused' <<<"$out")"

# ── 4. readonly without the grant ──
check no-preopen "$workdir/thermal.wasm:readonly"
want 4
has "init(256x32): err no preopen /sys/class/thermal"
echo "plugin-tier-test: [no preopen] exit 4 — init err no preopen /sys/class/thermal"

# ── 5. a socket import: refused as readonly, passes the gate as net ──
check net-as-readonly "$NET_WASM:readonly"
want 2
has "tier: readonly VIOLATION wasi:sockets/tcp@0.2.0"
echo "plugin-tier-test: [net.wasm:readonly] exit 2 — $(grep '^tier' <<<"$out")"
check net "$NET_WASM:net"
has "tier: net ok"
want 0
echo "plugin-tier-test: [net.wasm:net] exit 0 — tier: net ok"

# ── 8. The measured constraint (design §6), on the real /sys ──
# Thermal's guest lookup is a fixed label, "/sys/class/thermal";
# the host side varies to show the same real sensor file read through a
# safe /sys-rooted directory (ok) vs. through the narrower directory whose
# `thermal_zone0` entry is a relative symlink that leaves it (errno 63).
if [[ -e /sys/devices/virtual/thermal/thermal_zone0/temp ]]; then
    check sys-default "$workdir/thermal.wasm:readonly" --preopen "/sys/devices/virtual/thermal=/sys/class/thermal"
    want 0
    grep -qE '^  text [0-9]+,[0-9]+ "-?[0-9]+°C" (fg|warn|error)$' <<<"$out" || fail "no real-sensor 'text … \"N°C\"' draw"
    grep -q 'open /sys/class/thermal/thermal_zone0/temp:' <<<"$err" && fail "a real read through /sys/devices/virtual/thermal should not fail"
    echo "plugin-tier-test: [sys default, real /sys] exit 0 — $(grep '^  text' <<<"$out" | sed 's/^ *//')"

    check sys-narrow "$workdir/thermal.wasm:readonly" --preopen "/sys/class/thermal"
    want 0
    has '  text 8,0 "--°C" dim'
    grep -q 'open /sys/class/thermal/thermal_zone0/temp: NotPermitted' <<<"$err" \
        || fail "no 'open … NotPermitted' line (the measured errno 63 / WASI not-permitted)"
    echo "plugin-tier-test: [sys narrow, real /sys/class/thermal] exit 0 — --°C dim, $(grep 'open /sys/class/thermal' <<<"$err")"
else
    echo "plugin-tier-test: [sys default / sys narrow] SKIP — no /sys/devices/virtual/thermal/thermal_zone0 on this host"
fi

# ── 6. a readonly slot on a headless panel ──
case="panel"
cat > "$workdir/config.json" <<JSON
{"plugins":[{"name":"thermal","path":"$workdir/thermal.wasm","tier":"readonly","preopen":[{"host":"$sysfs","guest":"/sys/class/thermal"}]}]}
JSON
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!
for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"
XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 \
    "$strut" --no-status --config "$workdir/config.json" --log-plugins > "$workdir/strut.out" 2> "$workdir/strut.err" &
strut_pid=$!
started=$(date +%s%N)
while :; do
    n=$(grep -c '^\[plugin thermal\] render 1 draws' "$workdir/strut.err" || true)
    [[ "$n" -ge 1 ]] && break
    ms=$(( ($(date +%s%N) - started) / 1000000 ))
    if [[ $ms -ge 6000 ]] || ! kill -0 "$strut_pid" 2>/dev/null; then
        err="$(tail -40 "$workdir/strut.err")"
        fail "no '[plugin thermal] render 1 draws' within 6 s"
    fi
    sleep 0.05
done
ms=$(( ($(date +%s%N) - started) / 1000000 ))
grep -qF "[plugin thermal] preopen $sysfs -> /sys/class/thermal ro" "$workdir/strut.err" \
    || { err="$(tail -40 "$workdir/strut.err")"; fail "no grant line on the load path"; }
grep -q '^\[plugin thermal\] dead' "$workdir/strut.err" && { err="$(tail -40 "$workdir/strut.err")"; fail "thermal went dead"; }
echo "plugin-tier-test: [panel] $(grep -m1 '^\[plugin thermal\] render 1 draws' "$workdir/strut.err") after $ms ms"
stop_session

echo "plugin-tier-test: PASS — readonly 55°C warn / 45°C fg under a fake sysfs, pure exit 2, runtime-dir refused, no preopen exit 4, net.wasm readonly 2 / net ok, real /sys default reads vs. /sys/class/thermal errno 63, readonly panel slot renders, grants ro"
