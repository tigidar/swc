#!/usr/bin/env bash
# Headless check that the `ipcSockets` key of /etc/swc/config.json
# (ADR compositor-adr-0003 decision 6) sets each socket's tier or turns it
# off, and that turning `swc.sock` off makes `spawn` unreachable at every
# remaining entry point.
#
# Five compositor runs, each its own runtime dir and SWC_CONFIG:
#   1. {"ipcSockets":{"swc.sock":"off"}}    — swc.sock absent, the other two
#      present; the log names it off; spawn (Privileged) is denied on
#      swc-ctl.sock (Control) same as always — there is no higher tier left.
#   2. {"ipcSockets":{"swc.sock":"control"}} — swc.sock listens at tier
#      control; spawn on the default socket (swc.sock) is now denied, not
#      admitted — Control no longer satisfies Privileged.
#   3. {}                                    — three sockets, default tiers.
#   4. {"ipcSockets":{"swc.sock":"Off"}}    — a value that is not
#      privileged|control|observe|off is that socket off, not its natural
#      tier: swc.sock absent, the `; socket off` warning, spawn rc 1 on every
#      remaining socket, nothing spawned.
#   5. {"ipcSockets":{"swc.sock":"off"},}   — a file that is not
#      JSON is swc.sock off (the `; swc.sock off` warning), the two lower
#      tiers at their natural tier; spawn rc 1 everywhere, nothing spawned.
#
# No VM and no GPU: headless backend + pixman renderer. Run from the repo
# root inside `nix develop` (or via `make ipc-grants-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "ipc-grants-test: $b missing — run 'make build' first" >&2; exit 1; }
done

workdir="$(mktemp -d)"
runtime_dir=""
log=""
compositor_pid=""

cleanup() {
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$compositor_pid" ]] && wait "$compositor_pid" 2>/dev/null || true
    rm -rf "$workdir"
}
trap cleanup EXIT

fail() {
    echo "ipc-grants-test: FAIL — $*" >&2
    [[ -n "$log" ]] && { echo "--- compositor log ---" >&2; tail -30 "$log" >&2; }
    exit 1
}

# Starts the compositor with $1 as SWC_CONFIG, in a fresh runtime dir, and
# waits for swc-ro.sock — the last socket in every case below, so waiting on
# it guarantees every socket this config creates already exists.
start_compositor() {
    runtime_dir="$(mktemp -d)"
    chmod 700 "$runtime_dir"
    log="$runtime_dir/compositor.log"
    SWC_CONFIG="$1" XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
        "$binary" > "$log" 2>&1 &
    compositor_pid=$!
    for _ in $(seq 1 60); do
        [[ -S "$runtime_dir/swc-ro.sock" ]] && return 0
        sleep 0.25
    done
    fail "compositor never created swc-ro.sock (SWC_CONFIG=$1)"
}

stop_compositor() {
    kill "$compositor_pid" 2>/dev/null || true
    wait "$compositor_pid" 2>/dev/null || true
    compositor_pid=""
}

# ── Case 1: swc.sock off — absent, the other two present, spawn unreachable ──
cfg1="$workdir/case1.json"
printf '{"ipcSockets":{"swc.sock":"off"}}' > "$cfg1"
start_compositor "$cfg1"

[[ -S "$runtime_dir/swc.sock" ]] && fail "case 1: swc.sock exists, expected off"
[[ -S "$runtime_dir/swc-ctl.sock" ]] || fail "case 1: swc-ctl.sock missing"
[[ -S "$runtime_dir/swc-ro.sock" ]] || fail "case 1: swc-ro.sock missing"
grep -q '\[ipc\] swc.sock off (config)' "$log" || fail "case 1: log has no 'swc.sock off (config)' line"
echo "ipc-grants-test: case 1 — swc.sock off, swc-ctl.sock and swc-ro.sock present"

status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket swc-ctl.sock spawn touch "$workdir/a" > "$workdir/a.out" || status=$?
[[ "$status" -eq 1 ]] || fail "case 1: spawn on swc-ctl.sock exited $status, expected 1: $(cat "$workdir/a.out")"
grep -q '"type":"denied"' "$workdir/a.out" || fail "case 1: spawn on swc-ctl.sock reply is not type:denied: $(cat "$workdir/a.out")"
sleep 1
[[ -e "$workdir/a" ]] && fail "case 1: spawn on swc-ctl.sock was denied but $workdir/a exists"
echo "ipc-grants-test: case 1 — spawn denied on swc-ctl.sock, $workdir/a never appeared: spawn is unreachable at every socket"

stop_compositor

# ── Case 2: swc.sock control — default socket no longer admits spawn ──
cfg2="$workdir/case2.json"
printf '{"ipcSockets":{"swc.sock":"control"}}' > "$cfg2"
start_compositor "$cfg2"

grep -q "\[ipc\] listening on $runtime_dir/swc.sock tier=control" "$log" \
    || fail "case 2: log has no 'listening on .../swc.sock tier=control' line"
echo "ipc-grants-test: case 2 — swc.sock listens at tier=control"

status=0
XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" spawn touch "$workdir/b" > "$workdir/b.out" || status=$?
[[ "$status" -eq 1 ]] || fail "case 2: spawn on the default socket exited $status, expected 1: $(cat "$workdir/b.out")"
grep -q '"tier":"control"' "$workdir/b.out" || fail "case 2: spawn reply has no tier:control: $(cat "$workdir/b.out")"
sleep 1
[[ -e "$workdir/b" ]] && fail "case 2: spawn was denied but $workdir/b exists"
echo "ipc-grants-test: case 2 — spawn denied on the default (now control-tier) socket, $workdir/b never appeared"

stop_compositor

# ── Case 3: no ipcSockets key — three sockets, default tiers ──
cfg3="$workdir/case3.json"
printf '{}' > "$cfg3"
start_compositor "$cfg3"

for tier in privileged control observe; do
    grep -q "\[ipc\] listening on .* tier=$tier" "$log" || fail "case 3: log has no listening line for tier=$tier"
done
echo "ipc-grants-test: case 3 — three listening lines, one per default tier"

stop_compositor

# Cases 4 and 5: $1 = case number, $2 = the warning's fixed text.
# swc.sock absent, the two lower tiers listening at their natural tier, and
# spawn rc 1 on the default socket (gone) and on each remaining one.
unreadable_grant_case() {
    local n="$1" warning="$2" sock status marker
    [[ -S "$runtime_dir/swc.sock" ]] && fail "case $n: swc.sock exists, expected off"
    [[ -S "$runtime_dir/swc-ctl.sock" ]] || fail "case $n: swc-ctl.sock missing"
    [[ -S "$runtime_dir/swc-ro.sock" ]] || fail "case $n: swc-ro.sock missing"
    grep -qF "$warning" "$log" || fail "case $n: log has no '$warning' line"
    grep -q '\[ipc\] swc.sock off (config)' "$log" || fail "case $n: log has no 'swc.sock off (config)' line"
    grep -q '\[ipc\] listening on .* tier=privileged' "$log" && fail "case $n: a socket listens at tier=privileged"
    grep -q "\[ipc\] listening on $runtime_dir/swc-ctl.sock tier=control" "$log" || fail "case $n: swc-ctl.sock is not at tier=control"
    grep -q "\[ipc\] listening on $runtime_dir/swc-ro.sock tier=observe" "$log" || fail "case $n: swc-ro.sock is not at tier=observe"
    echo "ipc-grants-test: case $n — $(grep -F "$warning" "$log" | head -1)"
    echo "ipc-grants-test: case $n — swc.sock absent, swc-ctl.sock tier=control and swc-ro.sock tier=observe present, no tier=privileged listener"

    marker="$workdir/spawned-$n"
    status=0
    XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" spawn touch "$marker" > "$workdir/$n.out" 2>&1 || status=$?
    [[ "$status" -eq 1 ]] || fail "case $n: spawn on the default socket exited $status, expected 1: $(cat "$workdir/$n.out")"
    for sock in swc-ctl.sock swc-ro.sock; do
        status=0
        XDG_RUNTIME_DIR="$runtime_dir" "$swcmsg" --socket "$sock" spawn touch "$marker" > "$workdir/$n.out" || status=$?
        [[ "$status" -eq 1 ]] || fail "case $n: spawn on $sock exited $status, expected 1: $(cat "$workdir/$n.out")"
        grep -q '"type":"denied"' "$workdir/$n.out" || fail "case $n: spawn on $sock reply is not type:denied: $(cat "$workdir/$n.out")"
    done
    sleep 1
    [[ -e "$marker" ]] && fail "case $n: spawn was refused everywhere but $marker exists"
    echo "ipc-grants-test: case $n — spawn rc 1 on swc.sock (cannot connect), swc-ctl.sock and swc-ro.sock (denied), $marker never appeared"
}

# ── Case 4: an unreadable entry is that socket off, not its natural tier ──
cfg4="$workdir/case4.json"
printf '{"ipcSockets":{"swc.sock":"Off"}}' > "$cfg4"
start_compositor "$cfg4"
unreadable_grant_case 4 'config: ipcSockets.swc.sock "Off" is not privileged|control|observe|off; socket off'
stop_compositor

# ── Case 5: a file that is not JSON is swc.sock off ──
cfg5="$workdir/case5.json"
printf '{"ipcSockets":{"swc.sock":"off"},}' > "$cfg5"
start_compositor "$cfg5"
grep -q 'config: invalid JSON (.*); swc.sock off' "$log" || fail "case 5: log has no 'config: invalid JSON (…); swc.sock off' line"
unreadable_grant_case 5 '; swc.sock off'
stop_compositor

echo "ipc-grants-test: PASS — ipcSockets off drops a socket and logs it, a lowered tier denies spawn on the default socket, an absent key keeps the three default tiers, and an unreadable grant (a bad value, a file that is not JSON) is the narrowest one"
