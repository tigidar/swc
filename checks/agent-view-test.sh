#!/usr/bin/env bash
# Headless check of the agent view's scratch slot, shell side.
#
# One headless output (1920x1080, pixman). The view is `strut --toplevel-demo` with
# app id `agentica`, fill 2e 8b 57:
#
#   1. command — `agentui.command` in the config: the compositor spawns the demo
#                (so the pid matches) and parks it: `agent` is `hidden`, no
#                fill on screen, not in list-windows. strut docks an exclusive
#                zone. `agent-toggle` → `shown`, the fill on screen, the demo
#                configured to the usable area, not the output; again → `hidden`,
#                no fill, the tiled window focused again (get-focused). An
#                impostor (`toplevel-props-client agentica`) tiles, one warning,
#                and the toggle still shows the demo. The demo killed: reaped,
#                `absent`.
#   2. empty   — no command: `agent-toggle` → `absent` and the overlay's line
#                (E08080, ChatRole.Error) over its prompt (E0E0E0);
#                the impostor tiles and is not swapped in.
#   3. ui.pid  — no command: a group-writable file is refused (the demo tiles);
#                a 0600 file naming the demo's pid is accepted (parked).
#   4. input   — SWC_VIRTUAL_INPUT=1: `Super+A` through wtype shows the view
#                (checks/virtual-input-client.c as the command), typed keys
#                reach it, also after a window mapped under it; a second chord
#                hides it, then no key reaches it. Shutdown ends the child.
#   5. lock    — the real agentica window (`agentui --dump-text`) as the
#                command, `checks/fake-agent.sh` behind its socket: shown, `hello`
#                + Return answered, hidden; swaylock locks (the compositor logs the
#                SIGHUP cue), SIGUSR1 to swaylock unlocks; shown again → the
#                SIGUSR1 text dump holds neither the line nor the reply, the window
#                logged `lock: wiped`. With `{"agentui":{"wipeOnLock":false}}` in
#                overrides.json the line survives and the log says `lock: kept`.
#   6. chords  — shown, `Super+2` → hides first, then switches
#                (`"agent":"hidden"`, `activeWorkspace` 2); shown again, `Super+J`
#                → not executed (`get-focused` unchanged, `"agent":"shown"`).
#   7. keys    — `Super+S` spawns the configured
#                terminal with `-T "SWC Keybindings"` and the key list (a fake
#                terminal records its argv and maps a window); `Super+P` writes a
#                PNG under `$HOME/Pictures/Screenshots/` (grim, HOME = the workdir).
#
# Exit 0, < 180 s. No VM and no GPU. Run from the repo root inside `nix develop`
# (or via `make agent-view-test`).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

binary="out/compositor/nativeLink.dest/out"
strut="$root/out/strut/nativeLink.dest/out"
swcmsg="out/swcmsg/nativeLink.dest/out"
agentui="$root/out/agentui/nativeLink.dest/out"
for b in "$binary" "$strut" "$swcmsg" "$agentui"; do
    [[ -x "$b" ]] || { echo "agent-view-test: $b missing — run 'make build' first" >&2; exit 1; }
done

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
    echo "agent-view-test: FAIL — $*" >&2
    echo "--- compositor log ---" >&2
    tail -40 "$workdir/compositor.log" >&2 || true
    exit 1
}

fill_rgb="2e 8b 57"

# Pixels of colour $1 ("rr gg bb", lower-case hex) in `grim -o HEADLESS-1`.
pixels() {
    local ppm="$workdir/shot.ppm" header
    grim -t ppm -o HEADLESS-1 "$ppm" || fail "grim -o HEADLESS-1 failed"
    header=$(head -n 3 "$ppm" | wc -c) # "P6\n<w> <h>\n255\n"
    tail -c +"$((header + 1))" "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $1\$" || true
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

agent_is() { "$swcmsg" get-status | grep -qF "\"agent\":\"$1\""; }
fill_gone() { [[ "$(pixels "$fill_rgb")" -eq 0 ]]; }
fill_shown() { [[ "$(pixels "$fill_rgb")" -gt 0 ]]; }
windows_with() { "$swcmsg" list-windows | grep -qF "\"appId\":\"$1\""; }
log_has() { grep -qF "$1" "$workdir/compositor.log"; }
toggle() { "$swcmsg" agent-toggle | grep -qF '"type":"ok"' || fail "swcmsg agent-toggle"; }

# start_compositor <config file text> [env...]
start_compositor() {
    printf '%s\n' "$1" > "$workdir/config.json"; shift
    rm -f "$runtime_dir"/wayland-0* "$runtime_dir"/swc*.sock
    env XDG_RUNTIME_DIR="$runtime_dir" SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman WLR_LOG=error \
        SWC_CONFIG="$workdir/config.json" XDG_CONFIG_HOME="$workdir/config" "$@" \
        "$binary" > "$workdir/compositor.log" 2>&1 &
    compositor_pid=$!
    for _ in $(seq 1 60); do
        [[ -S "$runtime_dir/wayland-0" && -S "$runtime_dir/swc.sock" ]] && return 0
        sleep 0.25
    done
    fail "compositor never created its sockets"
}

wtype_bin="$(command -v wtype || true)"
if [[ -z "$wtype_bin" ]]; then
    echo "agent-view-test: wtype not on PATH — taking it from nixpkgs"
    wtype_bin="$(nix shell nixpkgs#wtype --command sh -c 'command -v wtype')"
fi
[[ -x "$wtype_bin" ]] || fail "wtype unavailable"

echo "agent-view-test: building the clients"
protocols=strutlib/resources/scala-native/protocols
for c in solid-client toplevel-props-client; do
    cc -o "$workdir/$c" "checks/$c.c" "$protocols/xdg-shell-protocol.c" -I"$protocols" \
        $(pkg-config --cflags --libs wayland-client)
done
cc -o "$workdir/virtual-input-client" checks/virtual-input-client.c "$protocols/xdg-shell-protocol.c" -I"$protocols" \
    $(pkg-config --cflags --libs wayland-client xkbcommon)

export XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 XDG_CONFIG_HOME="$workdir/config"

demo_command="[\"$strut\",\"--toplevel-demo\",\"--app-id\",\"agentica\"]"

# ── 1. agentui.command ──
echo "agent-view-test: run 1 — agentui.command"
start_compositor "{\"agentui\":{\"command\":$demo_command}}"
log_has "agentui.command: spawned pid" || fail "the command was not spawned"
wait_until "the demo never entered the slot: $("$swcmsg" get-status)" agent_is hidden
windows_with agentica && fail "the parked view is in list-windows"
fill_gone || fail "the parked view's fill is on screen"

"$strut" > "$workdir/strut.out" 2> "$workdir/strut.err" &
clients+=($!)
usable_narrowed() {
    usable=$("$swcmsg" list-outputs | grep -oE '"usableArea":\{"x":-?[0-9]+,"y":-?[0-9]+,"width":[0-9]+,"height":[0-9]+' | head -1)
    ux=$(grep -oE '"x":-?[0-9]+' <<<"$usable" | grep -oE '\-?[0-9]+')
    uy=$(grep -oE '"y":-?[0-9]+' <<<"$usable" | grep -oE '\-?[0-9]+')
    uw=$(grep -oE '"width":[0-9]+' <<<"$usable" | grep -oE '[0-9]+')
    uh=$(grep -oE '"height":[0-9]+' <<<"$usable" | grep -oE '[0-9]+')
    [[ -n "$uh" && "$uh" -lt 1080 ]]
}
wait_until "strut's exclusive zone never reached the usable area" usable_narrowed
echo "agent-view-test: usable area ${ux},${uy} ${uw}x${uh}"

"$workdir/solid-client" > "$workdir/solid.out" 2> "$workdir/solid.err" &
clients+=($!)
focused_id() { "$swcmsg" get-focused | grep -oE '"id":[0-9]+' | head -1 | grep -oE '[0-9]+' || true; }
has_focus() { [[ -n "$(focused_id)" ]]; }
wait_until "solid-client never took the focus: $("$swcmsg" get-focused)" has_focus
solid_id=$(focused_id)

toggle
agent_is shown || fail "after agent-toggle: $("$swcmsg" get-status)"
wait_until "the demo's fill never came on screen" fill_shown
configured() { grep -qE "^\[strut\] toplevel ${uw}x${uh} scale" "$workdir/compositor.log"; }
wait_until "the demo was not configured to the usable area ${uw}x${uh}: $(grep -E '^\[strut\] toplevel' "$workdir/compositor.log" | tail -3)" configured
shown_px=$(pixels "$fill_rgb")
# Above the fill's own font line: most of the usable area, nothing over the panel.
[[ "$shown_px" -le $((uw * uh)) && "$shown_px" -ge $((uw * uh * 9 / 10)) ]] \
    || fail "fill px $shown_px, want about ${uw}x${uh} (the usable area, not the output)"
echo "agent-view-test: shown — ${uw}x${uh}, fill px $shown_px"

"$swcmsg" close-focused > /dev/null || fail "swcmsg close-focused"
sleep 0.3
kill -0 "${clients[1]}" 2>/dev/null || fail "close-focused under the view closed the hidden window"

toggle
agent_is hidden || fail "after the second agent-toggle: $("$swcmsg" get-status)"
wait_until "the demo's fill is still on screen" fill_gone
[[ "$(focused_id)" == "$solid_id" ]] || fail "focus not restored to $solid_id: $("$swcmsg" get-focused)"
echo "agent-view-test: hidden — fill gone, window $solid_id focused"

"$workdir/toplevel-props-client" agentica > "$workdir/impostor.out" 2> "$workdir/impostor.err" &
clients+=($!)
wait_until "the impostor never mapped" grep -q '^MAPPED' "$workdir/impostor.out"
wait_until "the impostor is not in list-windows: $("$swcmsg" list-windows)" windows_with agentica
agent_is hidden || fail "the impostor changed the slot: $("$swcmsg" get-status)"
warnings=$(grep -c "app_id agentica from pid" "$workdir/compositor.log" || true)
[[ "$warnings" -eq 1 ]] || fail "impostor warnings: $warnings, want 1"
toggle
wait_until "the toggle after the impostor did not show the demo" fill_shown
toggle
wait_until "the demo's fill is still on screen after the impostor" fill_gone

"$swcmsg" reload-config | grep -qF '"type":"ok"' || fail "reload-config with agentui.command in the file"

# The child dies: reaped by the poll (no <defunct>), the slot and the claimant emptied.
demo_pid=$(grep -oE 'agentui.command: spawned pid [0-9]+' "$workdir/compositor.log" | grep -oE '[0-9]+$')
[[ -n "$demo_pid" ]] || fail "no spawned pid in the log"
kill "$demo_pid"
wait_until "the slot did not empty when the demo died: $("$swcmsg" get-status)" agent_is absent
reaped() { log_has "agentui.command: pid $demo_pid exited"; }
wait_until "the demo's exit was never reaped" reaped
[[ -z "$(ps -o stat= -p "$demo_pid" 2>/dev/null)" ]] || fail "pid $demo_pid is still in the process table after the reap"
echo "agent-view-test: the demo died — reaped, slot absent"
stop_all

# ── 2. no command, empty slot ──
echo "agent-view-test: run 2 — empty slot"
start_compositor '{}'
agent_is absent || fail "with no command: $("$swcmsg" get-status)"
[[ "$(pixels "e0 80 80")" -eq 0 ]] || fail "the overlay line colour on screen before the toggle"
toggle
line_shown() { [[ "$(pixels "e0 80 80")" -ge 1 ]]; }
prompt_shown() { [[ "$(pixels "e0 e0 e0")" -ge 1 ]]; }
wait_until "no overlay line: 0 px of E08080" line_shown
wait_until "no overlay prompt: 0 px of E0E0E0" prompt_shown
agent_is absent || fail "after the toggle on an empty slot: $("$swcmsg" get-status)"
"$workdir/toplevel-props-client" agentica > "$workdir/impostor2.out" 2> "$workdir/impostor2.err" &
clients+=($!)
wait_until "the impostor never mapped" grep -q '^MAPPED' "$workdir/impostor2.out"
wait_until "the impostor is not in list-windows: $("$swcmsg" list-windows)" windows_with agentica
agent_is absent || fail "the impostor entered the empty slot: $("$swcmsg" get-status)"
log_has "app_id agentica from pid" || fail "no warning for the impostor"
echo "agent-view-test: empty slot — overlay line, impostor tiled"
stop_all

# ── 3. ui.pid ──
echo "agent-view-test: run 3 — ui.pid"
start_compositor '{}'
mkdir -p "$runtime_dir/agentica"
# The subshell writes its own pid, then becomes the demo: the pid stays.
start_with_pidfile() { # <mode> <app id>
    ( f="$runtime_dir/agentica/ui.pid"; rm -f "$f"; sh -c 'echo $PPID' > "$f"; chmod "$1" "$f"
      exec "$strut" --toplevel-demo --app-id "$2" ) > "$workdir/pid.out" 2> "$workdir/pid.err" &
    clients+=($!)
}
start_with_pidfile 0660 agentica
wait_until "the demo under a group-writable ui.pid did not tile: $("$swcmsg" list-windows)" windows_with agentica
agent_is absent || fail "a group-writable ui.pid was accepted: $("$swcmsg" get-status)"
log_has "is writable by group or others" || fail "no warning for the group-writable ui.pid"
kill "${clients[-1]}"; wait "${clients[-1]}" 2>/dev/null || true; unset 'clients[-1]'
start_with_pidfile 0600 agentica
wait_until "a 0600 ui.pid was not accepted: $("$swcmsg" get-status) $("$swcmsg" list-windows)" agent_is hidden
echo "agent-view-test: ui.pid — 0660 refused, 0600 claimed"
stop_all

# ── 4. Super+A and the keyboard ──
echo "agent-view-test: run 4 — Super+A, keyboard focus"
start_compositor "{\"agentui\":{\"command\":[\"$workdir/virtual-input-client\"]}}" SWC_VIRTUAL_INPUT=1
wait_until "the probe never entered the slot: $("$swcmsg" get-status)" agent_is hidden
"$wtype_bin" -M logo a -m logo || fail "wtype Super+A exited $?"
wait_until "Super+A did not show the view: $("$swcmsg" get-status)" agent_is shown
"$wtype_bin" k || fail "wtype k exited $?"
key_k() { grep -q '^KEY 0x6b$' "$workdir/compositor.log"; }
wait_until "the shown view got no key" key_k
# A window mapped under the view takes the model's focus, not the keyboard.
"$workdir/solid-client" > "$workdir/solid2.out" 2> "$workdir/solid2.err" &
clients+=($!)
tiled_mapped() { "$swcmsg" list-windows | grep -qF '"id":'; }
wait_until "solid-client never mapped under the view" tiled_mapped
"$wtype_bin" j || fail "wtype j exited $?"
key_j() { grep -q '^KEY 0x6a$' "$workdir/compositor.log"; }
wait_until "a window mapped under the view took the keyboard" key_j
"$wtype_bin" -M logo a -m logo || fail "the second wtype Super+A exited $?"
wait_until "the second Super+A did not hide the view: $("$swcmsg" get-status)" agent_is hidden
keys_before=$(grep -c '^KEY ' "$workdir/compositor.log" || true)
"$wtype_bin" z || fail "wtype z exited $?"
sleep 0.5
keys_after=$(grep -c '^KEY ' "$workdir/compositor.log" || true)
grep -q '^KEY 0x7a$' "$workdir/compositor.log" && fail "the hidden view still gets keys ($keys_before -> $keys_after)"
echo "agent-view-test: Super+A — shown, key reached the view, hidden, no key"

kill -0 "$compositor_pid" 2>/dev/null || fail "compositor died"
# Shutdown: SIGTERM to the child.
probe_pid=$(grep -oE 'agentui.command: spawned pid [0-9]+' "$workdir/compositor.log" | grep -oE '[0-9]+$')
stop_all
gone() { ! kill -0 "$probe_pid" 2>/dev/null; }
wait_until "pid $probe_pid outlived the compositor" gone

# ── 5. lock: the window wipes ──
tool() { # tool <name> -> path to bin/<name> from nixpkgs
    command -v "$1" 2>/dev/null || echo "$(nix build --no-link --print-out-paths "nixpkgs#$1")/bin/$1"
}
swaylock="${SWAYLOCK:-$(tool swaylock)}"
[[ -x "$swaylock" ]] || fail "swaylock unavailable"
policy="$workdir/agentui.json"
printf '{"defaults":{},"overridable":["font","sidebarColumns","wipeOnLock","transcriptLines"]}' > "$policy"
overrides="$workdir/config/swc/overrides.json"
mkdir -p "$(dirname "$overrides")"
sock="$runtime_dir/agentica/agent.sock"
reply_text='hello, we are not connected to an LLM yet..'

# dump_text <file> — the window's text runs (SIGUSR1 under --dump-text), from the log lines after the signal.
dump_text() {
    local from n
    from=$(wc -l < "$workdir/compositor.log")
    kill -USR1 "$ui_pid"
    for _ in $(seq 1 40); do
        sleep 0.1
        n=$(tail -n +"$((from + 1))" "$workdir/compositor.log" | grep -c '^\[agentica-ui\] text ' || true)
        [[ "$n" -gt 0 ]] && break
    done
    sleep 0.2 # the rest of the dump
    tail -n +"$((from + 1))" "$workdir/compositor.log" | grep '^\[agentica-ui\] text ' > "$1" || true
}

# lock_run <overrides json> <want: wiped|kept>
lock_run() {
    printf '%s' "$1" > "$overrides"
    start_compositor "{\"agentui\":{\"command\":[\"$agentui\",\"--dump-text\"]}}" SWC_VIRTUAL_INPUT=1 \
        SWC_AGENTUI_CONFIG="$policy"
    mkdir -p "$runtime_dir/agentica"
    rm -f "$sock"
    socat "UNIX-LISTEN:$sock,fork,mode=600" "EXEC:$root/checks/fake-agent.sh" >> "$workdir/socat.log" 2>&1 &
    socat_pid=$!
    wait_until "the window never entered the slot: $("$swcmsg" get-status)" agent_is hidden
    ui_pid=$(grep -oE 'agentui.command: spawned pid [0-9]+' "$workdir/compositor.log" | grep -oE '[0-9]+$')
    linked() { log_has "[agentui] link: socket $sock"; }
    wait_until "the window never connected to $sock" linked
    toggle
    wait_until "agent-toggle did not show the window" agent_is shown
    sleep 0.3 # the keyboard enter
    "$wtype_bin" hello -k Return || fail "wtype hello -k Return exited $?"
    asked() { log_has "[agentica-ui] request query 0 (5 chars)"; }
    wait_until "hello + Return sent no query" asked
    answered() { dump_text "$workdir/before.txt"; grep -qF "$reply_text" "$workdir/before.txt"; }
    wait_until "the reply never reached the transcript: $(cat "$workdir/before.txt" 2>/dev/null)" answered
    grep -q ' hello$' "$workdir/before.txt" || fail "the typed line is not in the dump: $(cat "$workdir/before.txt")"
    toggle
    wait_until "agent-toggle did not hide the window" agent_is hidden

    XDG_RUNTIME_DIR="$runtime_dir" WAYLAND_DISPLAY=wayland-0 "$swaylock" --color 202020 > "$workdir/swaylock.log" 2>&1 &
    local lock_pid=$!
    clients+=("$lock_pid")
    locked() { log_has "session lock: locked"; }
    wait_until "swaylock never locked" locked
    cued() { log_has "[compositor] lock: SIGHUP to agent view pid $ui_pid"; }
    wait_until "the compositor sent no lock cue to pid $ui_pid" cued
    local want="$2"
    told() { log_has "[agentica-ui] lock: $want"; }
    wait_until "the window never logged 'lock: $want'" told
    kill -USR1 "$lock_pid"
    unlocked() { log_has "session lock: unlocked"; }
    wait_until "swaylock never unlocked on SIGUSR1" unlocked
    toggle
    wait_until "agent-toggle after the unlock did not show the window" agent_is shown
    dump_text "$workdir/after.txt"
    [[ -s "$workdir/after.txt" ]] || fail "no text dump after the unlock"
    kill -0 "$ui_pid" 2>/dev/null || fail "the window died on the lock cue"
    if [[ "$2" == wiped ]]; then
        grep -qE ' hello$|hello, we are' "$workdir/after.txt" && fail "the transcript survived the lock: $(cat "$workdir/after.txt")"
        [[ "$(grep -c '\[agentica-ui\] lock: kept' "$workdir/compositor.log" || true)" -eq 0 ]] || fail "both log lines"
    else
        grep -q ' hello$' "$workdir/after.txt" || fail "wipeOnLock false lost the line: $(cat "$workdir/after.txt")"
        grep -qF "$reply_text" "$workdir/after.txt" || fail "wipeOnLock false lost the reply"
    fi
    stop_all
}

echo "agent-view-test: run 5 — lock wipes the window"
lock_run '{}' wiped
echo "agent-view-test: lock — wipeOnLock default: cue sent to the hidden window, transcript gone, 'lock: wiped'"
lock_run '{"agentui":{"wipeOnLock":false}}' "kept (wipeOnLock false)"
echo "agent-view-test: lock — wipeOnLock false: the line and the reply survive, 'lock: kept'"

# ── 6. chords while the view is shown ──
echo "agent-view-test: run 6 — chords while shown"
start_compositor "{\"agentui\":{\"command\":$demo_command}}" SWC_VIRTUAL_INPUT=1
wait_until "the demo never entered the slot: $("$swcmsg" get-status)" agent_is hidden
"$workdir/solid-client" > "$workdir/solid3.out" 2> "$workdir/solid3.err" &
clients+=($!)
wait_until "solid-client never took the focus: $("$swcmsg" get-focused)" has_focus
tiled_id=$(focused_id)

"$wtype_bin" -M logo a -m logo || fail "wtype Super+A exited $?"
wait_until "Super+A did not show the view: $("$swcmsg" get-status)" agent_is shown

workspace_is() { "$swcmsg" get-status | grep -qF "\"activeWorkspace\":$1"; }
"$wtype_bin" -M logo 2 -m logo || fail "wtype Super+2 exited $?"
wait_until "Super+2 under the view did not switch to workspace 2: $("$swcmsg" get-status)" workspace_is 2
agent_is hidden || fail "Super+2 under the view did not hide it first: $("$swcmsg" get-status)"
echo "agent-view-test: Super+2 under the view — hidden, workspace 2 active"

"$wtype_bin" -M logo 1 -m logo || fail "wtype Super+1 exited $?"
wait_until "Super+1 did not switch back to workspace 1: $("$swcmsg" get-status)" workspace_is 1
"$wtype_bin" -M logo a -m logo || fail "the third wtype Super+A exited $?"
wait_until "the third Super+A did not show the view: $("$swcmsg" get-status)" agent_is shown

"$wtype_bin" -M logo j -m logo || fail "wtype Super+J exited $?"
sleep 0.3
[[ "$(focused_id)" == "$tiled_id" ]] || fail "Super+J under the view changed get-focused: was $tiled_id, now $(focused_id)"
agent_is shown || fail "Super+J under the view changed the slot: $("$swcmsg" get-status)"
echo "agent-view-test: Super+J under the view — get-focused unchanged, still shown"
stop_all

# ── 7. Super+S and Super+P ──
echo "agent-view-test: run 7 — Super+S overlay, Super+P screenshot"
fake_term="$workdir/fake-term.sh"
printf '#!/bin/sh\nprintf "%%s\\n" "$@" > "%s/term.args"\nexec "%s/toplevel-props-client" swc-keys\n' \
    "$workdir" "$workdir" > "$fake_term"
chmod 755 "$fake_term"
home="$workdir/home"
mkdir -p "$home"
start_compositor "{\"terminal\":\"$fake_term\"}" SWC_VIRTUAL_INPUT=1 HOME="$home"
"$wtype_bin" -M logo s -m logo || fail "wtype Super+S exited $?"
keys_mapped() { [[ -s "$workdir/term.args" ]] && "$swcmsg" list-windows | grep -qF '"id":'; }
wait_until "Super+S mapped no window: $("$swcmsg" list-windows)" keys_mapped
grep -qx 'SWC Keybindings' "$workdir/term.args" || fail "Super+S: no -T 'SWC Keybindings': $(head -5 "$workdir/term.args")"
for chord in 'Super+S' 'Super+P' 'Super+A' 'Super+L'; do
    grep -qF "$chord" "$workdir/term.args" || fail "Super+S: the key list has no $chord"
done
echo "agent-view-test: Super+S — the terminal got -T 'SWC Keybindings' and the key list, a window mapped"
"$wtype_bin" -M logo p -m logo || fail "wtype Super+P exited $?"
shot_written() {
    local f
    f=$(find "$home/Pictures/Screenshots" -name '*-HEADLESS-1.png' -size +0 2>/dev/null | head -1)
    [[ -n "$f" ]] && [[ "$(head -c 8 "$f" | od -An -tx1 | tr -d ' ')" == 89504e470d0a1a0a ]]
}
wait_until "Super+P wrote no PNG under $home/Pictures/Screenshots: $(ls -la "$home/Pictures/Screenshots" 2>&1)" shot_written
echo "agent-view-test: Super+P — $(basename "$(find "$home/Pictures/Screenshots" -name '*.png' | head -1)") written"
stop_all

echo "agent-view-test: PASS — claim by pid, usable area, focus restored, overlay line, impostor tiled, ui.pid trust, Super+A, lock wipes, chords while shown, Super+S overlay and Super+P PNG"
