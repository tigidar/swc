#!/usr/bin/env bash
# Headless check that strut reads its settings at
# start-up from the `strut` sections of swc's files — `$SWC_CONFIG` (here a
# system file declaring edge bottom) < $XDG_CONFIG_HOME/swc/overrides.json.
#
# Four runs against one headless compositor (1920x1080, pixman, no GPU):
#   1. system {"strut":{"edge":"bottom"}}, overrides
#      {"terminal":"foot","strut":{"thickness":24}}, no CLI flags — strut
#      logs "[strut] bottom panel 1920x24" (both layers over the defaults).
#   2. The same file, `--edge left` on the command line — strut logs
#      "[strut] left panel 24x1080" (CLI overrides the file's edge; the
#      file's thickness, 24, still applies).
#   3. A truncated overrides file, `{"strut":` — exactly one
#      "[strut] config:" warning, naming overrides.json, and
#      "[strut] bottom panel 1920x32" (the system layer; strut keeps running).
#   4. No overrides file, the legacy $XDG_CONFIG_HOME/strut/config.json
#      {"edge":"right"} — one deprecation line naming it, "[strut] right
#      panel 32x1080", and the legacy file still there.
#
# No VM and no GPU: headless backend + pixman renderer, ~10s. Run from the
# repo root inside `nix develop` (or via `make strut-config-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut_bin="out/strut/nativeLink.dest/out"
for b in "$binary" "$strut_bin"; do
    [[ -x "$b" ]] || { echo "strut-config-test: $b missing — run 'make build' first" >&2; exit 1; }
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
strut_pid=""

mkdir -p "$workdir/config/strut" "$workdir/config/swc"
overrides="$workdir/config/swc/overrides.json"
legacy="$workdir/config/strut/config.json"
echo '{"strut": {"edge": "bottom"}}' > "$workdir/system.json"

stop_strut() {
    [[ -n "$strut_pid" ]] && kill "$strut_pid" 2>/dev/null || true
    [[ -n "$strut_pid" ]] && wait "$strut_pid" 2>/dev/null || true
    strut_pid=""
}

cleanup() {
    stop_strut
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "strut-config-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -30 "$workdir/compositor.log" >&2
    exit 1
}

echo "strut-config-test: starting compositor (headless, pixman, 1 virtual output)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/wayland-0" ]] || fail "compositor never created a Wayland socket"

unset SWC_OVERRIDES
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config" \
    SWC_CONFIG="$workdir/system.json"

wait_for_log() {
    local pattern="$1" file="$2" tries="$3"
    for _ in $(seq 1 "$tries"); do
        grep -qF "$pattern" "$file" && return 0
        sleep 0.25
    done
    return 1
}

# ── 1. System says edge=bottom, overrides thickness=24; no CLI flags ──
cat > "$overrides" <<'EOF'
{"terminal":"foot","strut":{"thickness":24}}
EOF

"$strut_bin" > "$workdir/strut1.out" 2> "$workdir/strut1.err" &
strut_pid=$!
wait_for_log "[strut] bottom panel 1920x24" "$workdir/strut1.err" 40 \
    || fail "expected '[strut] bottom panel 1920x24', got: $(cat "$workdir/strut1.err")"
echo "strut-config-test: file-only config — $(grep '^\[strut\] bottom panel' "$workdir/strut1.err")"
stop_strut

# ── 2. Same file; --edge left on the CLI wins over the file's edge ──
"$strut_bin" --edge left > "$workdir/strut2.out" 2> "$workdir/strut2.err" &
strut_pid=$!
wait_for_log "[strut] left panel 24x1080" "$workdir/strut2.err" 40 \
    || fail "expected '[strut] left panel 24x1080' (CLI edge, file thickness), got: $(cat "$workdir/strut2.err")"
echo "strut-config-test: CLI overrides file edge — $(grep '^\[strut\] left panel' "$workdir/strut2.err")"
stop_strut

# ── 3. A truncated overrides file: one warning, the system layer, strut keeps running ──
printf '%s' '{"strut":' > "$overrides"

"$strut_bin" > "$workdir/strut3.out" 2> "$workdir/strut3.err" &
strut_pid=$!
wait_for_log "[strut] bottom panel 1920x32" "$workdir/strut3.err" 40 \
    || fail "expected '[strut] bottom panel 1920x32' (system layer after invalid JSON), got: $(cat "$workdir/strut3.err")"

warnings=$(grep -c '^\[strut\] config:' "$workdir/strut3.err" || true)
[[ "$warnings" -eq 1 ]] || fail "expected exactly one '[strut] config:' warning, saw $warnings: $(cat "$workdir/strut3.err")"
grep -qF "[strut] config: $overrides: invalid JSON" "$workdir/strut3.err" || fail "the warning does not name $overrides"
echo "strut-config-test: invalid JSON — one warning, defaults applied — $(grep '^\[strut\] config:' "$workdir/strut3.err")"

kill -0 "$strut_pid" 2>/dev/null || fail "strut died on invalid config instead of falling back to defaults"
echo "strut-config-test: strut still running after the invalid config"
stop_strut

# ── 4. No strut section: the legacy file stands in, with a deprecation line ──
rm -f "$overrides"
echo '{"edge":"right"}' > "$legacy"
"$strut_bin" > "$workdir/strut4.out" 2> "$workdir/strut4.err" &
strut_pid=$!
wait_for_log "[strut] right panel 32x1080" "$workdir/strut4.err" 40 \
    || fail "expected '[strut] right panel 32x1080' (legacy file), got: $(cat "$workdir/strut4.err")"
grep -qF "[strut] config: $legacy is deprecated" "$workdir/strut4.err" || fail "no deprecation line naming $legacy"
[[ -f "$legacy" ]] || fail "strut deleted the legacy file"
echo "strut-config-test: legacy file — $(grep '^\[strut\] right panel' "$workdir/strut4.err"), deprecation logged"
stop_strut

echo "strut-config-test: PASS — system < overrides strut sections applied, CLI overrides them, invalid JSON is one warning naming the file, the legacy file is read with a deprecation line"
