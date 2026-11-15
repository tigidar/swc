#!/usr/bin/env bash
# Headless check that text a user types reaches no log of the product
# (basecamp 1, journeys J3/J4; operator 2026-11-11: "we can not log passwords").
#
# One headless output, SWC_VIRTUAL_INPUT=1, every product binary at the most
# verbose log level it has: swc under WLR_LOG=debug, strut with --log-loop
# --log-pointer --log-plugins, agentica-ui (agentui.command, so its stderr is
# swc's) behind checks/fake-agent.sh on agent.sock. agentica-ui has no level; its
# --dump-text is a test hook that prints the transcript on SIGUSR1, not a log,
# and is not used. The marker Zq7canary is typed with wtype
#
#   a. into a focused client (checks/virtual-input-client.c, the terminal's
#      stand-in: its KEY lines prove the keys arrived; its stdout is the probe's,
#      not the product's, and is not scanned),
#   b. into the launcher: Super+R, marker, Escape,
#   c. into the agent view's input: Super+A, marker, Return — the query is sent
#      (`request query <id> (9 chars)`) and answered by the fake agent.
#
# Then every captured product file (swc's stdout+stderr with agentica-ui's in it,
# strut's stdout and stderr) is read. FAIL when one holds `Zq7canary`, `keycode=`,
# `keysym=`, or the marker's key codes in sequence, any separator: evdev
# 44 16 8 46 30 49 30 19 21, or the same +8 (xkb). The fake agent's and socat's
# output is the harness side of the wire, not the product's, and is not scanned.
#
# No VM and no GPU. Run from the repo root inside `nix develop` (or via
# `make typed-text-canary-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="$root/out/strut/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
agentui="$root/out/agentui/nativeLink.dest/out"
for b in "$binary" "$strut" "$swcmsg" "$agentui"; do
    [[ -x "$b" ]] || { echo "typed-text-canary-test: $b missing — run 'make build' first" >&2; exit 1; }
done

marker="Zq7canary"
workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
compositor_pid=""
clients=()
socat_pid=""

stop_all() {
    if [[ -n "$socat_pid" ]]; then
        pkill -P "$socat_pid" 2>/dev/null || true
        kill "$socat_pid" 2>/dev/null || true
        wait "$socat_pid" 2>/dev/null || true
        socat_pid=""
    fi
    for p in "${clients[@]:-}" "$compositor_pid"; do
        [[ -n "$p" ]] && kill "$p" 2>/dev/null || true
    done
    for p in "${clients[@]:-}" "$compositor_pid"; do
        [[ -n "$p" ]] && wait "$p" 2>/dev/null || true
    done
    clients=()
    compositor_pid=""
}
cleanup() {
    stop_all
    rm -rf "$workdir" "$runtime_dir"
}
trap cleanup EXIT

fail() {
    echo "typed-text-canary-test: FAIL — $*" >&2
    echo "--- compositor log (tail) ---" >&2
    tail -30 "$workdir/compositor.log" >&2 || true
    exit 1
}

# wait_until <what> <command...> — up to 10 s.
wait_until() {
    local what="$1"; shift
    for _ in $(seq 1 40); do
        "$@" && return 0
        sleep 0.25
    done
    fail "$what"
}

log_has() { grep -qF "$1" "$workdir/compositor.log"; }
agent_is() { "$swcmsg" get-status | grep -qF "\"agent\":\"$1\""; }

wtype_bin="$(command -v wtype || true)"
if [[ -z "$wtype_bin" ]]; then
    echo "typed-text-canary-test: wtype not on PATH — taking it from nixpkgs"
    wtype_bin="$(nix shell nixpkgs#wtype --command sh -c 'command -v wtype')"
fi
[[ -x "$wtype_bin" ]] || fail "wtype unavailable"

echo "typed-text-canary-test: building the probe client"
protocols=strutlib/resources/scala-native/protocols
cc -o "$workdir/virtual-input-client" checks/virtual-input-client.c "$protocols/xdg-shell-protocol.c" -I"$protocols" \
    $(pkg-config --cflags --libs wayland-client xkbcommon)

export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config"

printf '{"agentui":{"command":["%s"]}}\n' "$agentui" > "$workdir/config.json"
env SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=debug SWC_VIRTUAL_INPUT=1 \
    SWC_CONFIG="$workdir/config.json" "$binary" > "$workdir/compositor.log" 2>&1 &
compositor_pid=$!
sockets_up() { [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]]; }
wait_until "compositor never created its sockets" sockets_up

sock="$runtime_dir/agentica/agent.sock"
mkdir -p "$runtime_dir/agentica"
rm -f "$sock"
socat "UNIX-LISTEN:$sock,fork,mode=600" "EXEC:$root/checks/fake-agent.sh" > "$workdir/socat.log" 2>&1 &
socat_pid=$!

"$strut" --log-loop --log-pointer --log-plugins > "$workdir/strut.out" 2> "$workdir/strut.err" &
clients+=($!)

wait_until "the agent view never entered the slot: $("$swcmsg" get-status)" agent_is hidden
linked() { log_has "[agentui] link: socket $sock"; }
wait_until "agentica-ui never connected to $sock" linked

# ── a. a focused client ──
echo "typed-text-canary-test: a — focused client"
"$workdir/virtual-input-client" > "$workdir/probe.out" 2> "$workdir/probe.err" &
clients+=($!)
wait_until "the probe client never mapped" grep -q '^MAPPED' "$workdir/probe.out"
"$wtype_bin" "$marker" || fail "wtype $marker exited $?"
wait_until "the marker never reached the client: $(grep '^KEY ' "$workdir/probe.out" | tr '\n' ' ')" \
    grep -q '^KEY 0x79$' "$workdir/probe.out"
keys="$(grep '^KEY ' "$workdir/probe.out" | tr '\n' ' ')"
[[ "$keys" == "KEY 0x5a KEY 0x71 KEY 0x37 KEY 0x63 KEY 0x61 KEY 0x6e KEY 0x61 KEY 0x72 KEY 0x79 " ]] \
    || fail "the client got $keys, want $marker"

# ── b. the launcher ──
echo "typed-text-canary-test: b — launcher"
probe_keys=$(grep -c '^KEY ' "$workdir/probe.out")
"$wtype_bin" -M logo r -m logo || fail "wtype Super+R exited $?"
scanned() { log_has "[launcher] path scan:"; }
wait_until "Super+R did not open the launcher: no '[launcher] path scan' line" scanned
"$wtype_bin" "$marker" || fail "wtype $marker into the launcher exited $?"
sleep 0.3
"$wtype_bin" -k Escape || fail "wtype Escape exited $?"
sleep 0.3
[[ "$(grep -c '^KEY ' "$workdir/probe.out")" -eq "$probe_keys" ]] \
    || fail "the launcher was not open: the marker reached the client"

# ── c. the agent view's input, submitted ──
echo "typed-text-canary-test: c — agent view, submitted"
"$wtype_bin" -M logo a -m logo || fail "wtype Super+A exited $?"
wait_until "Super+A did not show the view: $("$swcmsg" get-status)" agent_is shown
sleep 0.3 # the keyboard enter
"$wtype_bin" "$marker" -k Return || fail "wtype $marker -k Return exited $?"
asked() { log_has "[agentica-ui] request query 0 (${#marker} chars)"; }
wait_until "the marker was not submitted: no 'request query 0 (${#marker} chars)'" asked
sleep 1 # the answer, and anything logged after it
kill -0 "$compositor_pid" 2>/dev/null || fail "compositor died"
stop_all

# ── the scan ──
evdev="44 16 8 46 30 49 30 19 21"
xkb="52 24 16 54 38 57 38 27 29"
hits=0
for f in compositor.log strut.out strut.err; do
    path="$workdir/$f"
    [[ -f "$path" ]] || fail "$f was not captured"
    for needle in "$marker" "keycode=" "keysym="; do
        if grep -qF "$needle" "$path"; then
            echo "typed-text-canary-test: $f holds '$needle':" >&2
            grep -nF "$needle" "$path" | head -5 >&2 || true
            hits=$((hits + 1))
        fi
    done
    numbers=" $(grep -oE '[0-9]+' "$path" | tr '\n' ' ' || true)"
    for seq in "$evdev" "$xkb"; do
        if [[ "$numbers" == *" $seq "* ]]; then
            echo "typed-text-canary-test: $f holds the key codes $seq in sequence" >&2
            hits=$((hits + 1))
        fi
    done
done
lines=$(cat "$workdir/compositor.log" "$workdir/strut.out" "$workdir/strut.err" | wc -l)
[[ "$hits" -eq 0 ]] || fail "$hits typed-text hit(s) in $lines captured log lines"

echo "typed-text-canary-test: PASS — $marker typed into a client, the launcher and the agent view (submitted); 0 hits in $lines captured log lines"
