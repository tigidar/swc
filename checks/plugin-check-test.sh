#!/usr/bin/env bash
# Headless check of `strut --plugin-check <path>[:tier]` and its
# stable exit codes. No compositor, no Wayland, no config file.
#
# Hermetic half (fixtures from `make fixture`, part of `make test`):
#   pure.wasm      → exit 0, `tier: pure ok`, `render: 0x0, 0 draws`; its
#                    sha256 field equals `sha256sum`
#   empty file     → exit 1, sha256 e3b0c442…7852b855
#   pure.core.wasm → exit 1, not a component
#   no-render.wasm → exit 1, `missing export: render`
#   needs-cli.wasm → exit 2, the tier line names wasi:cli/environment@0.2.0,
#                    no guest code runs (no init line)
#   spin.wasm      → exit 3, deadline in < 1 s
#   init-err.wasm  → exit 4, `init(256x32): err no sensor`
# Non-hermetic half (the SDK's Clock, its own toolchain — design §7): each
# case prints SKIP (77) when CLOCK_WASM is absent and does not fail the run.
#   clock          → exit 0, `render: …, 2 draws`, `text 8,0 "tick 1" fg`
#   clock:net      → exit 0 (a narrower component passes a wider tier)
#
# Run from the repo root inside `nix develop` (or via `make plugin-check-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

strut_bin="out/strut/nativeLink.dest/out"
fx="out/wasm-fixtures"
CLOCK_WASM="${CLOCK_WASM:-$(dirname "$root")/strut-widget-example/target/scala-3.8.3-RC1-wasm.4/strut-widget-example-fastopt/main.wasm}"

[[ -x "$strut_bin" ]] || { echo "plugin-check-test: $strut_bin missing — run 'make build' first" >&2; exit 1; }
for f in pure needs-cli spin no-render init-err; do
    [[ -f "$fx/$f.wasm" ]] || { echo "plugin-check-test: $fx/$f.wasm missing — run 'make fixture' first" >&2; exit 1; }
done

fail() {
    echo "plugin-check-test: FAIL [$case] — $*" >&2
    echo "--- stdout ---" >&2; echo "$out" >&2
    echo "--- stderr ---" >&2; echo "$err" >&2
    exit 1
}

# check <case> <arg> [extra args…] → sets rc, out (stdout), err (stderr), ms
check() {
    case="$1"; shift
    local o e t0
    o="$(mktemp)"; e="$(mktemp)"
    t0=$(date +%s%N)
    set +e
    env -u WAYLAND_DISPLAY "$strut_bin" --plugin-check "$@" >"$o" 2>"$e"
    rc=$?
    set -e
    ms=$(( ($(date +%s%N) - t0) / 1000000 ))
    out="$(cat "$o")"; err="$(cat "$e")"
    rm -f "$o" "$e"
}

has()   { grep -qxF -- "$1" <<<"$out" || fail "stdout lacks '$1'"; }
lacks() { ! grep -qE -- "$1" <<<"$out" || fail "stdout has /$1/"; }
want()  { [[ $rc -eq $1 ]] || fail "exit $rc, want $1"; }

# ── hermetic ──
check pure "$fx/pure.wasm"
want 0
has "tier: pure ok"; has "init(256x32): ok"; has "poll-interval-ms: 1000"
has "render: 0x0, 0 draws"; has "warnings: none"
grep -q '^file: .* sha256 [0-9a-f]\{64\})$' <<<"$out" || fail "no file line with a sha256"
grep -qF "[plugin pure] pure: init" <<<"$err" || fail "host.log line not on stderr"
echo "plugin-check-test: [pure] exit 0 — $(grep '^render' <<<"$out")"

# The digest comes from OpenSSL through the JCA seam; no JVM suite
# reaches that path, so the Native binary is checked against sha256sum here.
want_sum="$(sha256sum "$fx/pure.wasm" | cut -d' ' -f1)"
got_sum="$(sed -n 's/^file: .* sha256 \([0-9a-f]\{64\}\))$/\1/p' <<<"$out")"
[[ "$got_sum" == "$want_sum" ]] || fail "sha256 '$got_sum', sha256sum '$want_sum'"
echo "plugin-check-test: [sha256 = sha256sum] $got_sum"

empty="$(mktemp --suffix=.wasm)"
check sha256-empty "$empty"
rm -f "$empty"
want 1
grep -q '^file: .* (0 bytes, sha256 e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855)$' <<<"$out" \
    || fail "no file line with the SHA-256 of the empty input"
echo "plugin-check-test: [sha256 empty file] exit 1 — sha256 e3b0c442…7852b855"

check core "$fx/pure.core.wasm"
want 1
grep -q '^error: not a component' <<<"$out" || fail "no 'error: not a component' line"
echo "plugin-check-test: [core module] exit 1 — $(grep '^error' <<<"$out" | cut -c1-60)…"

check no-render "$fx/no-render.wasm"
want 1
has "error: missing export: render"; lacks '^init'
echo "plugin-check-test: [no-render] exit 1 — missing export: render"

check needs-cli "$fx/needs-cli.wasm"
want 2
has "imports: wasi:cli/environment@0.2.0"
has "tier: pure VIOLATION wasi:cli/environment@0.2.0"
lacks '^(init|start)'
echo "plugin-check-test: [needs-cli] exit 2 — $(grep '^tier' <<<"$out")"

check spin "$fx/spin.wasm"
want 3
has "start(256x32): deadline exceeded"
(( ms < 1000 )) || fail "took ${ms} ms, want < 1000"
echo "plugin-check-test: [spin] exit 3 in ${ms} ms — deadline exceeded"

check init-err "$fx/init-err.wasm"
want 4
has "init(256x32): err no sensor"
echo "plugin-check-test: [init-err] exit 4 — init err no sensor"

# ── non-hermetic: the SDK Clock ──
skips=0
if [[ -f "$CLOCK_WASM" ]]; then
    check clock "$CLOCK_WASM"
    want 0
    has "tier: pure ok"
    grep -qE '^render: [0-9]+x[0-9]+, 2 draws$' <<<"$out" || fail "no 'render: …, 2 draws' line"
    has '  text 8,0 "tick 1" fg'
    echo "plugin-check-test: [clock] exit 0 — $(grep '^render' <<<"$out")"

    check clock-net "$CLOCK_WASM:net"
    want 0
    has "tier: net ok"
    echo "plugin-check-test: [clock:net] exit 0 — tier: net ok"
else
    for c in clock clock-net; do
        echo "plugin-check-test: [$c] SKIP (77) — $CLOCK_WASM missing; build it with: cd ../strut-widget-example && nix develop --command make build"
        skips=$((skips + 1))
    done
fi

echo "plugin-check-test: PASS — exit codes 0 / 1 / 1 / 2 / 3 / 4 on the fixtures, sha256 = sha256sum and the empty-input digest; Clock cases skipped: $skips"
