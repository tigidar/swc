#!/usr/bin/env bash
# Headless check of the administrator's cap
# (`/etc/strut/policy.json`, `$STRUT_POLICY` for tests) over a plugin's own
# grant ask. Fully hermetic: `--plugin-check` on the `pure.wasm` fixture
# (`make fixture`), `:readonly` so its (otherwise unused) imports still pass
# the tier gate — its admission runs regardless of whether the
# guest actually touches the preopen.
#
#   1. No policy file ($STRUT_POLICY points at a path that does not exist):
#      `--preopen /sys=/sys` survives unchanged ("absent policy = no cap",
#      today's behaviour) — a `preopen /sys -> /sys ro` line, no warning.
#   2. A policy allowing only `/proc/pressure`: the same `--preopen /sys`
#      ask is dropped — no `preopen /sys` line, one warning naming the
#      policy file and `/sys`; the plugin still runs (`init(...): ok`), only
#      the grant is gone.
#
# Run from the repo root inside `nix develop` (or via `make policy-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

strut_bin="out/strut/nativeLink.dest/out"
fx="out/wasm-fixtures/pure.wasm"
[[ -x "$strut_bin" ]] || { echo "policy-test: $strut_bin missing — run 'make build' first" >&2; exit 1; }
[[ -f "$fx" ]] || { echo "policy-test: $fx missing — run 'make fixture' first" >&2; exit 1; }

workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

fail() {
    echo "policy-test: FAIL [$case] — $*" >&2
    echo "--- stdout ---" >&2; echo "$out" >&2
    exit 1
}

# check <case> <STRUT_POLICY path> → sets rc, out (stdout)
check() {
    case="$1"; policy="$2"
    local o
    o="$(mktemp)"
    set +e
    STRUT_POLICY="$policy" env -u WAYLAND_DISPLAY "$strut_bin" \
        --plugin-check "$fx:readonly" --preopen /sys=/sys >"$o" 2>/dev/null
    rc=$?
    set -e
    out="$(cat "$o")"; rm -f "$o"
}

has()   { grep -qxF -- "$1" <<<"$out" || fail "stdout lacks '$1'"; }
lacks() { ! grep -qF -- "$1" <<<"$out" || fail "stdout has '$1'"; }

# ── 1. no policy file: the ask applies unchanged ──
check no-file "$workdir/no-such-policy.json"
[[ $rc -eq 0 ]] || fail "exit $rc, want 0"
has "policy: $workdir/no-such-policy.json"
has "preopen /sys -> /sys ro"
! grep -q 'outside the policy cap' <<<"$out" || fail "a warning appeared with no policy file"
echo "policy-test: [no policy file] exit 0 — $(grep '^preopen' <<<"$out"), no cap warning"

# ── 2. a policy allowing only /proc/pressure: the /sys ask is dropped ──
cat > "$workdir/policy.json" <<'JSON'
{"plugins":{"preopen":["/proc/pressure"]}}
JSON
check capped "$workdir/policy.json"
[[ $rc -eq 0 ]] || fail "exit $rc, want 0 (the plugin itself still runs; only the grant is gone)"
lacks "preopen /sys -> /sys ro"
grep -qF "$workdir/policy.json: plugins[pure]: preopen /sys outside the policy cap; dropped" <<<"$out" \
    || fail "no warning naming the policy file and the dropped grant"
has "init(256x32): ok"
echo "policy-test: [capped to /proc/pressure] exit 0 — no /sys grant, $(grep 'outside the policy cap' <<<"$out")"

echo "policy-test: PASS — no policy file leaves the ask unchanged; a policy cap drops the grant outside it, with one warning, and the plugin still runs"
