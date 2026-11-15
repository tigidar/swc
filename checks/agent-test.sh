#!/usr/bin/env bash
# Headless check of the agent supervisor with checks/fake-agent.sh
# (bash, no JVM) as the configured `agent.command`.
#
# Driven over IPC like chat-test (`swcmsg chat <text>` opens the overlay and
# submits). Asserts, in order:
#   - no agent child before the first query (spawned on demand, not at start);
#   - `chat hello` spawns it once (its `env` reaches it) and its `text` line
#     is rastered in the agent colour A0D0A0; `chat again` reuses it;
#   - an undecodable line (`garbage`) gives an error line (E08080), and the
#     reply after it is still read;
#   - `kill -9` of the child mid-query (`hang`) → "agent exited (status 137)"
#     in the log and an error line on screen, no <defunct> child; the next
#     query respawns;
#   - SIGTERM to the compositor sends SIGTERM to the agent.
#
# Socket variant (a second compositor): `agent` without `command`
# connects to $XDG_RUNTIME_DIR/agentica/agent.sock, where
# `socat UNIX-LISTEN:…,fork EXEC:checks/fake-agent.sh` stands in for the
# agentica harness unit. Asserts: no connection before the first query; the
# reply is rastered as above over one connection, and swc has no agent
# child; killing the listener mid-query → "agent unavailable (connection
# closed)" and an error line; with the socket gone → "agent unavailable
# (connect: …)"; a restarted listener is reconnected on the next query;
# `swcmsg exit` runs `agent.wipeCommand` and closes the connection.
#
# Headless backend + pixman, ~10 s. Run from the repo root inside
# `nix develop` (or via `make agent-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
for b in "$binary" "$swcmsg"; do
    [[ -x "$b" ]] || { echo "agent-test: $b missing — run 'make build' first" >&2; exit 1; }
done

workdir="$(mktemp -d)"
runtime_dir="$(mktemp -d)"
chmod 700 "$runtime_dir"
log="$workdir/compositor.log"
compositor_pid=""

runtime_dir2="$(mktemp -d)"
chmod 700 "$runtime_dir2"
socat_pid=""

cleanup() {
    [[ -n "$compositor_pid" ]] && kill "$compositor_pid" 2>/dev/null || true
    [[ -n "$socat_pid" ]] && { pkill -P "$socat_pid" 2>/dev/null; kill "$socat_pid" 2>/dev/null; } || true
    pkill -f "$root/checks/fake-agent.sh" 2>/dev/null || true
    rm -rf "$workdir" "$runtime_dir" "$runtime_dir2"
}
trap cleanup EXIT

fail() {
    echo "agent-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -40 "$log" >&2
    exit 1
}

# Pixels of colour $2 ("rr gg bb", lower-case hex) in `grim -o HEADLESS-1`.
pixels() {
    local ppm="$workdir/$1.ppm" header
    grim -t ppm -o HEADLESS-1 "$ppm" || fail "grim -o HEADLESS-1 failed"
    header=$(head -n 3 "$ppm" | wc -c) # "P6\n<w> <h>\n255\n"
    tail -c +"$((header + 1))" "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $2$" || true
}

# Wait until colour $2 has more than $3 pixels; prints the count.
more_than() {
    local n=0
    for _ in $(seq 1 40); do
        n=$(pixels "$1" "$2")
        [[ "$n" -gt "$3" ]] && break
        sleep 0.25
    done
    echo "$n"
}

agent_children() { ps -o pid=,stat=,args= --ppid "$compositor_pid" | grep fake-agent.sh || true; }
spawns() { grep -c '\[agent\] spawned pid' "$log" || true; }
chat() { "$swcmsg" chat "$1" > "$workdir/chat.out" || fail "swcmsg chat $1: $(cat "$workdir/chat.out")"; }

cat > "$workdir/config.json" <<JSON
{"agent": {"command": ["bash", "$root/checks/fake-agent.sh"], "env": {"FAKE_AGENT_TAG": "agent-test"}}}
JSON

echo "agent-test: starting compositor (headless, pixman, fake agent configured)"
XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    SWC_CONFIG="$workdir/config.json" SWC_OVERRIDES="$workdir/no-overrides.json" \
    "$binary" > "$log" 2>&1 &
compositor_pid=$!

for _ in $(seq 1 60); do
    [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir/swc.sock" ]] || fail "compositor never created the IPC socket"
export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0
grep -q "config: agent bash $root/checks/fake-agent.sh" "$log" || fail "agent config not read"

# ── spawned on the first query, not at start-up ──────────────────────
[[ -z "$(agent_children)" ]] || fail "agent running before any query: $(agent_children)"
[[ "$(pixels before "a0 d0 a0")" -eq 0 ]] || fail "agent colour on screen before the chat opened"

chat hello
agent1=$(more_than hello "a0 d0 a0" 0)
[[ "$agent1" -gt 0 ]] || fail "no reply line: 0 px of A0D0A0 after 'chat hello'"
[[ "$(spawns)" -eq 1 ]] || fail "expected 1 spawn after 'chat hello', saw $(spawns)"
grep -q "fake-agent: started pid .* tag=agent-test" "$log" || fail "agent.env did not reach the child"
grep -q "fake-agent: query 0" "$log" || fail "query 0 never reached the agent"
echo "agent-test: 'chat hello' — one spawn, reply A0D0A0 ${agent1} px"

chat again
agent2=$(more_than again "a0 d0 a0" "$agent1")
[[ "$agent2" -gt "$agent1" ]] || fail "second reply not rendered (A0D0A0 ${agent1} -> ${agent2} px)"
[[ "$(spawns)" -eq 1 ]] || fail "second query respawned the agent ($(spawns) spawns)"

# ── an undecodable line is an error line; reading goes on ────────────
[[ "$(pixels pre-garbage "e0 80 80")" -eq 0 ]] || fail "error colour on screen before any error"
chat garbage
err1=$(more_than garbage-err "e0 80 80" 0)
[[ "$err1" -gt 0 ]] || fail "no error line for the undecodable line"
agent3=$(more_than garbage "a0 d0 a0" "$agent2")
[[ "$agent3" -gt "$agent2" ]] || fail "reply after the undecodable line not rendered"
grep -q '\[agent\] undecodable line (this is not json)' "$log" || fail "undecodable line not logged"
echo "agent-test: 'chat garbage' — error E08080 ${err1} px, reply still read"

children=$(agent_children)
[[ -n "$children" ]] || fail "agent is not the compositor's direct child"
grep -q ' Z' <<<"$children" && fail "agent child is <defunct>: $children"
agent_pid=$(awk 'NR==1 {print $1}' <<<"$children")

# ── kill -9 mid-query: exit reported, reaped, next query respawns ────
chat hang
for _ in $(seq 1 20); do grep -q "fake-agent: hanging on 3" "$log" && break; sleep 0.1; done
grep -q "fake-agent: hanging on 3" "$log" || fail "query 3 never reached the agent"
kill -9 "$agent_pid"
for _ in $(seq 1 40); do grep -q "\[agent\] pid $agent_pid: agent exited (status 137)" "$log" && break; sleep 0.1; done
grep -q "\[agent\] pid $agent_pid: agent exited (status 137)" "$log" || fail "kill -9 not reported as 'agent exited (status 137)'"
err2=$(more_than killed "e0 80 80" "$err1")
[[ "$err2" -gt "$err1" ]] || fail "no error line for the agent's exit"
ps -o stat= --ppid "$compositor_pid" | grep -q Z && fail "zombie child after kill -9"
echo "agent-test: kill -9 $agent_pid — 'agent exited (status 137)', error ${err2} px, no Z child"

chat respawned
agent4=$(more_than respawned "a0 d0 a0" "$agent3")
[[ "$agent4" -gt "$agent3" ]] || fail "no reply after the respawn"
[[ "$(spawns)" -eq 2 ]] || fail "expected 2 spawns after the respawn, saw $(spawns)"
new_pid=$(agent_children | awk 'NR==1 {print $1}')
[[ -n "$new_pid" && "$new_pid" != "$agent_pid" ]] || fail "no new agent child"

# ── compositor shutdown SIGTERMs the agent ───────────────────────────
kill -TERM "$compositor_pid"
for _ in $(seq 1 40); do kill -0 "$compositor_pid" 2>/dev/null || break; sleep 0.1; done
kill -0 "$compositor_pid" 2>/dev/null && fail "compositor did not exit on SIGTERM"
compositor_pid=""
grep -q "\[agent\] shutdown: SIGTERM to pid $new_pid" "$log" || fail "shutdown did not SIGTERM the agent"
for _ in $(seq 1 20); do kill -0 "$new_pid" 2>/dev/null || break; sleep 0.1; done
kill -0 "$new_pid" 2>/dev/null && fail "agent $new_pid outlived the compositor"
echo "agent-test: fork variant PASS — on-demand spawn, replies rendered, undecodable line, kill -9 reported and reaped, respawn, SIGTERM on shutdown"

# ══ Socket variant — socat stands in for agentica-harness ══
command -v socat >/dev/null || fail "socat not on PATH (nix develop provides it)"
sock="$runtime_dir2/agentica/agent.sock"
mkdir -m 700 "$runtime_dir2/agentica"
socat_log="$workdir/socat.log"
log="$workdir/compositor-socket.log"
wipes="$workdir/wipes"

start_listener() {
    FAKE_AGENT_TAG=agent-test-socket socat "UNIX-LISTEN:$sock,fork,mode=600" \
        "EXEC:bash $root/checks/fake-agent.sh" >> "$socat_log" 2>&1 &
    socat_pid=$!
    for _ in $(seq 1 40); do [[ -S "$sock" ]] && break; sleep 0.05; done
    [[ -S "$sock" ]] || fail "socat never created $sock"
}
# The listener and its per-connection children (each running fake-agent.sh).
stop_listener() {
    pkill -P "$socat_pid" 2>/dev/null || true
    kill "$socat_pid" 2>/dev/null || true
    wait "$socat_pid" 2>/dev/null || true
    socat_pid=""
}
connects() { grep -c '\[agent\] connected to' "$log" || true; }

# No `command`: the socket defaults to $XDG_RUNTIME_DIR/agentica/agent.sock.
cat > "$workdir/config-socket.json" <<JSON
{"agent": {"wipeCommand": ["bash", "-c", "echo wiped >> $wipes"]}}
JSON

start_listener
echo "agent-test: starting compositor (socket variant, socat on $sock)"
XDG_RUNTIME_DIR="$runtime_dir2" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
    SWC_CONFIG="$workdir/config-socket.json" SWC_OVERRIDES="$workdir/no-overrides.json" \
    "$binary" > "$log" 2>&1 &
compositor_pid=$!
for _ in $(seq 1 60); do
    [[ -S "$runtime_dir2/wayland-0" && -S "$runtime_dir2/swc.sock" ]] && break
    sleep 0.25
done
[[ -S "$runtime_dir2/swc.sock" ]] || fail "compositor never created the IPC socket (socket variant)"
export XDG_RUNTIME_DIR="$runtime_dir2" WAYLAND_DISPLAY=wayland-0
grep -q "config: agent socket $sock" "$log" || fail "agent.socket default not read"

# ── connected on the first query, not at start-up ────────────────────
[[ "$(connects)" -eq 0 ]] || fail "connected before any query"
grep -q "fake-agent: started" "$socat_log" && fail "a connection reached socat before any query"
chat hello
s1=$(more_than s-hello "a0 d0 a0" 0)
[[ "$s1" -gt 0 ]] || fail "no reply line over the socket: 0 px of A0D0A0"
[[ "$(connects)" -eq 1 ]] || fail "expected 1 connect after 'chat hello', saw $(connects)"
grep -q "fake-agent: query 0" "$socat_log" || fail "query 0 never reached the socat stand-in"
[[ -z "$(agent_children)" ]] || fail "socket mode forked an agent child: $(agent_children)"
chat again
s2=$(more_than s-again "a0 d0 a0" "$s1")
[[ "$s2" -gt "$s1" ]] || fail "second reply over the socket not rendered"
[[ "$(connects)" -eq 1 ]] || fail "second query reconnected ($(connects) connects)"
echo "agent-test: socket — 'chat hello' + 'chat again' over one connection, reply A0D0A0 ${s2} px, no child"

# ── listener killed mid-query: transcript line, then reconnect ───────
chat hang
for _ in $(seq 1 20); do grep -q "fake-agent: hanging on 2" "$socat_log" && break; sleep 0.1; done
grep -q "fake-agent: hanging on 2" "$socat_log" || fail "query 2 never reached the socat stand-in"
stop_listener
for _ in $(seq 1 40); do grep -q "agent unavailable (connection closed)" "$log" && break; sleep 0.1; done
grep -q "\[agent\] $sock: agent unavailable (connection closed)" "$log" || fail "listener kill not reported as 'agent unavailable (connection closed)'"
e1=$(more_than s-closed "e0 80 80" 0)
[[ "$e1" -gt 0 ]] || fail "no error line for the closed connection"
rm -f "$sock"
chat down
for _ in $(seq 1 40); do grep -q "agent unavailable (connect: " "$log" && break; sleep 0.1; done
grep -q "\[agent\] $sock: agent unavailable (connect: No such file or directory)" "$log" || fail "absent socket not reported as 'agent unavailable (connect: …)'"
e2=$(more_than s-down "e0 80 80" "$e1")
[[ "$e2" -gt "$e1" ]] || fail "no error line for the absent socket"
echo "agent-test: socket — listener killed → 'connection closed', socket absent → 'connect: …', error ${e2} px"

start_listener
chat back
s3=$(more_than s-back "a0 d0 a0" "$s2")
[[ "$s3" -gt "$s2" ]] || fail "no reply after the listener came back"
[[ "$(connects)" -eq 2 ]] || fail "expected 2 connects after the listener came back, saw $(connects)"

# ── session end: wipeCommand runs, the connection is closed ──────────
[[ ! -e "$wipes" ]] || fail "wipeCommand ran before session end"
closed_before=$(grep -c "fake-agent: stdin closed" "$socat_log" || true)
"$swcmsg" exit > /dev/null || fail "swcmsg exit failed"
for _ in $(seq 1 40); do kill -0 "$compositor_pid" 2>/dev/null || break; sleep 0.1; done
kill -0 "$compositor_pid" 2>/dev/null && fail "compositor did not exit on swcmsg exit"
compositor_pid=""
for _ in $(seq 1 40); do [[ -s "$wipes" ]] && break; sleep 0.05; done
[[ "$(cat "$wipes" 2>/dev/null)" == "wiped" ]] || fail "swcmsg exit did not run agent.wipeCommand once"
grep -q "\[agent\] shutdown: closing $sock" "$log" || fail "shutdown did not close the agent connection"
closed_after() { grep -c "fake-agent: stdin closed" "$socat_log" || true; }
for _ in $(seq 1 40); do [[ "$(closed_after)" -gt "$closed_before" ]] && break; sleep 0.1; done
[[ "$(closed_after)" -gt "$closed_before" ]] || fail "the stand-in never saw the connection close"
stop_listener
echo "agent-test: PASS — fork variant, and socket variant: on-demand connect, replies, connection closed / socket absent reported, reconnect, wipe on exit"
