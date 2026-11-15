#!/usr/bin/env bash
# Headless check that strut --wasm-spike instantiates a WIT
# component over the wasmtime C API and calls its exports.
#
#   pure.wasm      → exit 0, prints "poll-interval-ms = 1000", host.log reached
#   needs-cli.wasm → exit 2, instantiation refused naming wasi:cli/environment
#   spin.wasm      → exit 3, epoch deadline traps poll-interval-ms in < 1 s
#
# The components come from `make fixture` (wasm-tools, no Scala toolchain).
# No compositor, no Wayland. Run from the repo root inside `nix develop`
# (or via `make wasm-spike-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

strut_bin="out/strut/nativeLink.dest/out"
fx="out/wasm-fixtures"
[[ -x "$strut_bin" ]] || { echo "wasm-spike-test: $strut_bin missing — run 'make build' first" >&2; exit 1; }
for f in pure needs-cli spin; do
    [[ -f "$fx/$f.wasm" ]] || { echo "wasm-spike-test: $fx/$f.wasm missing — run 'make fixture' first" >&2; exit 1; }
done

fail() {
    echo "wasm-spike-test: FAIL — $*" >&2
    exit 1
}

# run <fixture> → sets rc, out (stdout), err (stderr)
run() {
    local o e
    o="$(mktemp)"; e="$(mktemp)"
    set +e
    env -u WAYLAND_DISPLAY "$strut_bin" --wasm-spike "$fx/$1.wasm" >"$o" 2>"$e"
    rc=$?
    set -e
    out="$(cat "$o")"; err="$(cat "$e")"
    rm -f "$o" "$e"
}

run pure
[[ $rc -eq 0 ]] || fail "pure.wasm: exit $rc, want 0; stderr: $err"
grep -qx "poll-interval-ms = 1000" <<<"$out" || fail "pure.wasm: stdout '$out' lacks 'poll-interval-ms = 1000'"
grep -qF "[wasm] pure: init" <<<"$err" || fail "pure.wasm: host.log line missing; stderr: $err"
echo "wasm-spike-test: pure.wasm exit 0 — $out"

run needs-cli
[[ $rc -eq 2 ]] || fail "needs-cli.wasm: exit $rc, want 2; stderr: $err"
grep -qF "wasi:cli/environment@0.2.0" <<<"$(grep 'instantiate refused' <<<"$err")" \
    || fail "needs-cli.wasm: refusal does not name wasi:cli/environment@0.2.0; stderr: $err"
echo "wasm-spike-test: needs-cli.wasm exit 2 — $(grep 'instantiate refused' <<<"$err")"

t0=$(date +%s%N)
run spin
ms=$(( ($(date +%s%N) - t0) / 1000000 ))
[[ $rc -eq 3 ]] || fail "spin.wasm: exit $rc, want 3; stderr: $err"
grep -qF "poll-interval-ms trapped" <<<"$err" || fail "spin.wasm: no trap line; stderr: $err"
(( ms < 1000 )) || fail "spin.wasm: took ${ms} ms, want < 1000"
echo "wasm-spike-test: spin.wasm exit 3 in ${ms} ms (process) — $(grep 'trapped' <<<"$err" | head -1)"

echo "wasm-spike-test: PASS — exit codes 0 / 2 / 3"
