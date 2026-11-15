#!/usr/bin/env bash
# Headless check of `pure`-tier WASM plugins as panel slots.
#
# The SDK's reference Clock (../strut-widget-example, its own toolchain —
# design §7, hence not in `make test`) runs as a plugin of a strut docked on
# a headless swc; the spin fixture (poll-interval-ms never returns)
# runs beside it. Three sessions, each with a fresh compositor:
#   1. --plugin clock.wasm --log-plugins: `[plugin clock] init <w>x<h>` (the
#      Clock's own host.log line) once, >= 3 `render 2 draws` in 3.5 s;
#   2. + --plugin spin.wasm: `[plugin spin] failed: deadline` within 1 s,
#      `[plugin spin] dead` after the third retry, Clock still rendering and
#      strut still alive;
#   3. a config entry with recycle_after 3: `recycled after 3 renders`
#      within 5 s, renders continue, no `init failed`.
# `strut:widget@0.2.0`, the `procfs` host import:
#   0. the Clock is the frozen `@0.1.0` build (`--plugin-check` lists
#      `exports: strut:widget/widget@0.1.0`) — sessions 1–3 are the `@0.1.0`
#      case; the SDK's Load (`@0.2.0`, readonly) checks as `load N.NN`;
#   4. --plugin load.wasm:readonly, no policy file: `[plugin load] render 1
#      draws` >= 1, no `failed:`;
#   5. the same under $STRUT_POLICY with `procfs: ["stat"]`: `[plugin load]
#      procfs loadavg: not allowed` and `failed: init failed: procfs loadavg:
#      not allowed` (the `!load` placeholder), no render.
# Every session's compositor log shows exactly one strut layer surface.
#
# CLOCK_WASM or LOAD_WASM missing → exit 77 (skip) with the SDK build command.
# Run from the repo root inside `nix develop` (or via `make plugin-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

CLOCK_WASM="${CLOCK_WASM:-$(dirname "$root")/strut-widget-example/target/scala-3.8.3-RC1-wasm.4/strut-widget-example-fastopt/main.wasm}"
LOAD_WASM="${LOAD_WASM:-$(dirname "$root")/strut-widget-example/load/target/scala-3.8.3-RC1-wasm.4/strut-widget-example-load-fastopt/main.wasm}"
SPIN_WASM="${SPIN_WASM:-out/wasm-fixtures/spin.wasm}"

if [[ ! -f "$CLOCK_WASM" ]]; then
    echo "plugin-test: SKIP — $CLOCK_WASM missing; build it with:" >&2
    echo "  cd ../strut-widget-example && nix develop --command make build" >&2
    exit 77
fi
if [[ ! -f "$LOAD_WASM" ]]; then
    echo "plugin-test: SKIP — $LOAD_WASM missing; build it with:" >&2
    echo "  cd ../strut-widget-example && nix develop --command make build WIDGET=load" >&2
    exit 77
fi

binary="out/compositor/nativeLink.dest/out"
strut="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut"; do
    if [[ ! -x "$b" ]]; then
        echo "plugin-test: $b missing — run 'make build' first" >&2
        exit 1
    fi
done
[[ -f "$SPIN_WASM" ]] || { echo "plugin-test: $SPIN_WASM missing — run 'make fixture' first" >&2; exit 1; }

workdir="$(mktemp -d)"
runtime_dir=""
compositor_pid=""
strut_pid=""

stop_session() {
    [[ -n "$strut_pid" ]] && kill "$strut_pid" 2>/dev/null || true
    [[ -n "$strut_pid" ]] && wait "$strut_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    [[ -n "$runtime_dir" ]] && rm -rf "$runtime_dir"
    strut_pid=""
    compositor_pid=""
    runtime_dir=""
}

cleanup() {
    stop_session
    rm -rf "$workdir"
}
trap cleanup EXIT

session=""
fail() {
    echo "plugin-test: FAIL [$session] — $*" >&2
    echo "--- strut stderr ---" >&2
    tail -40 "$workdir/$session.err" >&2 || true
    echo "--- compositor log ---" >&2
    tail -20 "$workdir/$session.compositor.log" >&2 || true
    exit 1
}

cp "$CLOCK_WASM" "$workdir/clock.wasm"
cp "$SPIN_WASM" "$workdir/spin.wasm"
cp "$LOAD_WASM" "$workdir/load.wasm"
echo '{}' > "$workdir/empty.json"
# No policy file at all = no cap, whatever /etc/strut holds on this host.
export STRUT_POLICY="$workdir/no-policy.json"

# start_session <name> <strut args...>: fresh compositor, strut with the args.
start_session() {
    session="$1"; shift
    runtime_dir="$(mktemp -d)"
    chmod 700 "$runtime_dir"
    XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
        "$binary" > "$workdir/$session.compositor.log" 2>&1 &
    compositor_pid=$!
    for _ in $(seq 1 60); do
        [[ -S "$runtime_dir/wayland-0" ]] && break
        sleep 0.25
    done
    [[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"
    XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 \
        "$strut" --no-status "$@" > "$workdir/$session.out" 2> "$workdir/$session.err" &
    strut_pid=$!
    started=$(date +%s%N)
}

elapsed_ms() { echo $(( ($(date +%s%N) - started) / 1000000 )); }

# wait_for <pattern> <min count> <ms>: poll strut's stderr until it has the count.
wait_for() {
    local pattern="$1" want="$2" limit="$3"
    while :; do
        local n
        n=$(grep -c -- "$pattern" "$workdir/$session.err" || true)
        [[ "$n" -ge "$want" ]] && return 0
        [[ "$(elapsed_ms)" -ge "$limit" ]] && return 1
        kill -0 "$strut_pid" 2>/dev/null || fail "strut exited while waiting for '$pattern'"
        sleep 0.05
    done
}

one_surface() {
    local n
    n=$(grep -c '^\[layer-shell\] new surface: strut$' "$workdir/$session.compositor.log" || true)
    [[ "$n" -eq 1 ]] || fail "compositor logged $n strut layer surfaces, expected exactly 1"
}

# ── 0. versions: the frozen @0.1.0 Clock, the @0.2.0 Load reading loadavg ──
session=versions
"$strut" --plugin-check "$workdir/clock.wasm" > "$workdir/$session.err" 2>&1 || fail "--plugin-check clock.wasm exit $?"
grep -qxF 'exports: strut:widget/widget@0.1.0' "$workdir/$session.err" || fail "the Clock is not the frozen @0.1.0 build"
"$strut" --plugin-check "$workdir/load.wasm:readonly" > "$workdir/$session.err" 2>&1 || fail "--plugin-check load.wasm:readonly exit $?"
grep -qxF 'exports: strut:widget/widget@0.2.0' "$workdir/$session.err" || fail "Load does not export widget@0.2.0"
grep -qxF 'imports: strut:widget/procfs@0.2.0' "$workdir/$session.err" || fail "Load does not import procfs@0.2.0"
load_text=$(grep -oE 'text [0-9]+,[0-9]+ "load [0-9]+\.[0-9]{2}" fg' "$workdir/$session.err" || true)
[[ -n "$load_text" ]] || fail "Load's first frame is not 'load N.NN'"
echo "plugin-test: [versions] clock exports widget@0.1.0; load exports widget@0.2.0, imports procfs@0.2.0, renders $load_text"

# ── 1. Clock alone ──
start_session clock --config "$workdir/empty.json" --plugin "$workdir/clock.wasm" --log-plugins
wait_for '^\[plugin clock\] render 2 draws ' 3 3500 \
    || fail "fewer than 3 '[plugin clock] render 2 draws' lines within 3.5 s"
inits=$(grep -cE '^\[plugin clock\] init [0-9]+x[0-9]+$' "$workdir/$session.err" || true)
[[ "$inits" -eq 1 ]] || fail "'[plugin clock] init <w>x<h>' logged $inits times, expected once"
one_surface
echo "plugin-test: [clock] $(grep -m1 '^\[plugin clock\] init' "$workdir/$session.err"); $(grep -c '^\[plugin clock\] render 2 draws' "$workdir/$session.err") renders in $(elapsed_ms) ms"
stop_session

# ── 2. Clock + spin: spin fails on its deadline, then dies; Clock carries on ──
start_session spin --config "$workdir/empty.json" --plugin "$workdir/clock.wasm" --plugin "$workdir/spin.wasm" --log-plugins
wait_for '^\[plugin spin\] failed: deadline' 1 1000 \
    || fail "no '[plugin spin] failed: deadline' within 1 s"
echo "plugin-test: [spin] first deadline after $(elapsed_ms) ms"
wait_for '^\[plugin spin\] dead' 1 30000 \
    || fail "no '[plugin spin] dead' within 30 s"
attempts=$(grep -c '^\[plugin spin\] failed: deadline' "$workdir/$session.err" || true)
[[ "$attempts" -eq 4 ]] || fail "spin failed $attempts times before dead, expected 4 (first + 3 retries)"
before=$(grep -c '^\[plugin clock\] render 2 draws' "$workdir/$session.err" || true)
sleep 2.5
after=$(grep -c '^\[plugin clock\] render 2 draws' "$workdir/$session.err" || true)
[[ "$after" -gt "$before" ]] || fail "Clock stopped rendering after spin died ($before -> $after)"
kill -0 "$strut_pid" 2>/dev/null || fail "strut died"
one_surface
echo "plugin-test: [spin] $(grep -m1 '^\[plugin spin\] dead' "$workdir/$session.err") after $attempts deadlines; Clock renders $before -> $after; strut alive"
stop_session

# ── 3. recycle_after 3 from the config file ──
cat > "$workdir/recycle.json" <<JSON
{"plugins":[{"name":"clock","path":"$workdir/clock.wasm","recycle_after":3}]}
JSON
start_session recycle --config "$workdir/recycle.json" --log-plugins
wait_for '^\[plugin clock\] recycled after 3 renders$' 1 5000 \
    || fail "no '[plugin clock] recycled after 3 renders' within 5 s"
first=$(grep -c '^\[plugin clock\] render 2 draws' "$workdir/$session.err" || true)
wait_for '^\[plugin clock\] render 2 draws' $((first + 2)) 8000 \
    || fail "renders did not continue after the recycle"
grep -q 'init failed' "$workdir/$session.err" && fail "a recycle logged 'init failed'"
one_surface
echo "plugin-test: [recycle] recycled after 3 renders; renders $first -> $(grep -c '^\[plugin clock\] render 2 draws' "$workdir/$session.err"), no init failed"
stop_session

# ── 4. Load (@0.2.0, readonly) reads /proc/loadavg through procfs ──
start_session load --config "$workdir/empty.json" --plugin "$workdir/load.wasm:readonly" --log-plugins
wait_for '^\[plugin load\] render 1 draws ' 1 3000 \
    || fail "no '[plugin load] render 1 draws' within 3 s"
grep -q '^\[plugin load\] failed:' "$workdir/$session.err" && fail "Load logged a failure"
one_surface
echo "plugin-test: [load] $(grep -m1 '^\[plugin load\] render 1 draws' "$workdir/$session.err") after $(elapsed_ms) ms"
stop_session

# ── 5. a policy without loadavg: refused, init fails, the !load placeholder ──
echo '{"plugins":{"procfs":["stat"]}}' > "$workdir/no-loadavg.json"
STRUT_POLICY="$workdir/no-loadavg.json" start_session load-refused --config "$workdir/empty.json" --plugin "$workdir/load.wasm:readonly" --log-plugins
wait_for '^\[plugin load\] failed: init failed: procfs loadavg: not allowed$' 1 3000 \
    || fail "no '[plugin load] failed: init failed: procfs loadavg: not allowed' within 3 s"
grep -qx '\[plugin load\] procfs loadavg: not allowed' "$workdir/$session.err" \
    || fail "the host did not log '[plugin load] procfs loadavg: not allowed'"
grep -q '^\[plugin load\] render ' "$workdir/$session.err" && fail "Load rendered under a policy without loadavg"
kill -0 "$strut_pid" 2>/dev/null || fail "strut died"
one_surface
echo "plugin-test: [load-refused] $(grep -m1 '^\[plugin load\] procfs' "$workdir/$session.err"); $(grep -m1 '^\[plugin load\] failed' "$workdir/$session.err")"
stop_session

echo "plugin-test: PASS — Clock (@0.1.0) renders as a slot, spin's deadline costs only its slot, recycle re-inits cleanly, Load (@0.2.0) reads loadavg through procfs and is refused by a policy without it"
