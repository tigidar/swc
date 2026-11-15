{ pkgs, compositorPackage, swcmsgPackage, strutPackage, agentuiPackage, ... }:

# The agent view in a booted VM (agentica-window design §7, round 2).
# The packaged compositor on the DRM backend (real key input), the packaged
# agentica-ui as a user unit (the stand-in for the real unit: `Restart=on-failure`,
# `--pid-file %t/agentica/ui.pid`), `socat UNIX-LISTEN` + a derivation of
# checks/fake-agent.sh on agent.sock (the stand-in for the harness).
#
# Checks: ui.pid 0600 with the sidecar's pid and no temporary left, `agent:
# hidden` within 10 s (claim through ui.pid, no `agentui.command`); Super+A →
# `shown`; a typed line → agent colour pixels (the reply through the socket);
# Super+A → `hidden`, get-focused names the window that had focus; `kill -9`
# while shown → `absent`, Super+A before systemd restarts it (`RestartSec`) → the
# overlay's "Agentic workflow is not enabled" (E08080 line, E0E0E0 prompt);
# the restart → `hidden` with a new pid, Super+A → `shown`; a lock hides the view
# and Super+A is a no-op under it; the compositor logs the lock cue
# (SIGHUP) to the sidecar's pid, the sidecar logs `lock: wiped` and lives; no `Z` child of the compositor; `systemctl
# stop` (SIGTERM, a clean exit) removes ui.pid. Tab, Down, Return on the
# shown view connects the first connector: the stats pane's colour (B0E0D0).
# Seven Down to the second session and Return: the stats pane goes, its
# `graph` line is the transcript (A0D0A0, the listener's FAKE_AGENT_V2=1).
# After the typed line's reply, Tab Tab Down `b` bookmarks the reply:
# the stand-in logs (FAKE_AGENT_LOG) `"roots":[7001]`, its `graph` node id.
# The stand-in runs in delta mode (FAKE_AGENT_DELTA=1,
# `graph-delta`): that node reached the window in a two-node delta, never in a
# whole snapshot — the window's journal has the `link: graph … 2 nodes, delta` line.
# After that attach the stand-in's `graph` lists the first session's conv;
# the sidebar dump holds the first conversation's title (`hello`) exactly once.
# After the query steps, the window's journal has no `line too long`
# (the `graph` lines above would have hit the old 64 KiB `text` cap otherwise).
# Typed `biggraph` (one 200 000-byte `graph` line) lists `big-conv`;
# typed `hugegraph` (one 4 194 305-byte `graph` line, 1 byte over the 4 MiB cap,
# then a normal `graph` with no conversations) shows "conversation too large for
# the list" and drops `big-conv` (the reader read on past the dropped line); the
# journal has one `graph too long`, no `line too long`; `afterhuge` is then sent,
# reaches the stand-in and is in the dump.
# `ab`, Left, Delete leaves "a" in the editor; Return submits it, and
# the stand-in's log holds a query with that text.
# Shown, `Super+2` hides the view first, then switches — `get-status`
# reports `"agent":"hidden"` and `"activeWorkspace":2`.
# After the next typing step, the caret colour (FFD700) is on screen.
# The stand-in's `graph` after the bookmark carries it; Tab Tab to the
# sidebar, seven Down to its row under Bookmarks, `u`: the stand-in logs
# `"type":"unmark"` for bookmark-1.
# After the reply, Tab Tab Shift+Up Ctrl+C copies it; once the view is
# hidden, `wl-paste --no-newline` in the testuser's session prints the stand-in's
# reply exactly, and the focus goes back to the probe.
# The restarted sidecar copies the reply the same way (wl-paste prints
# it); the lock's wipe logs `copy: cleared`, and after the unlock (SIGUSR1 to
# swaylock) `wl-paste` in the session does not print the reply.
# After the kill -9 restart (whose own reconnect notes once — a `kill -9`
# never runs the pure core's `Disconnected` path, so it alone has no disconnect note
# to show), a `systemctl --user restart agent-sock` drops and restores agent.sock
# under the same, still-running sidecar: the journal's `--dump-text` dump of the
# expanded Status root (Return on it, row found from the dump as the headless check
# does) holds both `agent: not enabled` and, last (newest), `agent: connected`.
# After the unlock, Super+A and a typed `afterlock`: its delta merges into
# the wiped map — its reply is in a dump, the journal after `lock: wiped` holds no
# `graph: delta out of order`, and /tmp/fake-agent.log holds no `"id":-6` (attach).

let
  # A package, so the listener execs it by a store path and its shebang is bash.
  fakeAgent = pkgs.runCommand "fake-agent" { } ''
    install -Dm755 ${./fake-agent.sh} $out/bin/fake-agent
    patchShebangs $out/bin/fake-agent
  '';

  uiPid = "/run/user/1000/agentica/ui.pid";

  # Long enough for `absent`, one Super+A and its grim; short against the check.
  restartSec = 20;

  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    # The virtual-keyboard global, so the guest's own `wtype` can hold a
    # key down the way a real held key does — on top of, not instead of, the real
    # DRM-backed seat the rest of this check drives with `send_key`/`send_chars`.
    export SWC_VIRTUAL_INPUT=1
    exec ${compositorPackage}/bin/compositor
  '';

  # Every user-side command: the testuser's runtime dir, display and manager.
  asUser = pkgs.writeShellScript "as-user" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    export PATH=${pkgs.lib.makeBinPath [ pkgs.systemd pkgs.coreutils pkgs.util-linux swcmsgPackage strutPackage pkgs.swaylock pkgs.wl-clipboard pkgs.wtype ]}:$PATH
    exec "$@"
  '';

  # A window that takes the focus before the first Super+A. Detached: `su -c` returns.
  startProbe = pkgs.writeShellScript "start-probe" ''
    setsid strut --toplevel-demo --app-id focus-probe > /tmp/probe.out 2>&1 < /dev/null &
  '';

  startSwaylock = pkgs.writeShellScript "start-swaylock" ''
    setsid swaylock --color 000000 > /tmp/swaylock.out 2>&1 < /dev/null &
  '';

  # Pixels of colour $1 ("rr gg bb") on the whole screen.
  colourPixels = pkgs.writeShellScript "colour-pixels" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils pkgs.gnugrep pkgs.grim ]}
    ppm=$(mktemp)
    grim -t ppm "$ppm"
    header=$(head -n 3 "$ppm" | wc -c)
    tail -c +$((header + 1)) "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $1$" || true
    rm -f "$ppm"
  '';
in
pkgs.testers.runNixOSTest {
  name = "agentica-window-vm-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [ compositorPackage swcmsgPackage pkgs.procps ];

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
    };

    systemd.tmpfiles.rules = [ "d /run/user/1000 0700 testuser testuser -" ];

    security.pam.services.compositor.startSession = true;
    security.pam.services.swaylock = { };

    systemd.services.compositor = {
      description = "Scala Compositor";
      wantedBy = [ "multi-user.target" ];
      after = [ "systemd-user-sessions.service" ];
      conflicts = [ "getty@tty1.service" ];

      serviceConfig = {
        ExecStart = compositorLauncher;
        User = "testuser";
        TTYPath = "/dev/tty1";
        TTYReset = "yes";
        TTYVHangup = "yes";
        TTYVTDisallocate = "yes";
        StandardInput = "tty-force";
        StandardOutput = "journal";
        StandardError = "journal";
        PAMName = "compositor";
        SyslogIdentifier = "compositor";
      };
    };

    # Started by the script once the compositor is up, as the session would.
    systemd.user.services.agent-sock = {
      description = "agent.sock stand-in (socat + fake-agent)";
      serviceConfig = {
        ExecStartPre = "${pkgs.coreutils}/bin/mkdir -p -m 700 %t/agentica";
        Environment = [ "FAKE_AGENT_V2=1" "FAKE_AGENT_DELTA=1" "FAKE_AGENT_LOG=/tmp/fake-agent.log" ];
        ExecStart = "${pkgs.socat}/bin/socat UNIX-LISTEN:%t/agentica/agent.sock,fork,unlink-early,mode=600 EXEC:${fakeAgent}/bin/fake-agent";
      };
    };

    systemd.user.services.agentica-ui = {
      description = "agentica-ui sidecar stand-in";
      environment.WAYLAND_DISPLAY = "wayland-0";
      unitConfig.StartLimitIntervalSec = 0;
      serviceConfig = {
        ExecStartPre = "${pkgs.coreutils}/bin/mkdir -p -m 700 %t/agentica";
        ExecStart = "${agentuiPackage}/bin/agentica-ui --pid-file %t/agentica/ui.pid --dump-text";
        Restart = "on-failure";
        RestartSec = restartSec;
      };
    };
  };

  testScript = ''
    import json, re

    def user(cmd):
        return machine.succeed(f"su testuser -s /bin/sh -c {json.dumps('${asUser} ' + cmd)}")

    def status():
        return user("swcmsg get-status")

    def wait_agent(state, timeout=10):
        machine.wait_until_succeeds(
            f"su testuser -s /bin/sh -c '${asUser} swcmsg get-status' | grep -qF '\"agent\":\"{state}\"'",
            timeout=timeout)

    def assert_agent(state):
        out = status()
        assert f'"agent":"{state}"' in out, out

    def wait_workspace(n, timeout=10):
        machine.wait_until_succeeds(
            f"su testuser -s /bin/sh -c '${asUser} swcmsg get-status' | grep -qF '\"activeWorkspace\":{n}'",
            timeout=timeout)

    def focused_id():
        m = re.search(r'"id":(\d+)', user("swcmsg get-focused"))
        return m.group(1) if m else None

    def pixels(colour):
        return int(user(f"${colourPixels} '{colour}'").strip())

    # `op` is test(1)'s: -gt for "on screen", -eq for "gone".
    def wait_pixels(colour, op="-gt", than=0):
        count = json.dumps("${asUser} ${colourPixels} " + repr(colour))
        machine.wait_until_succeeds(f"test $(su testuser -s /bin/sh -c {count}) {op} {than}", timeout=20)
        return pixels(colour)

    def sidecar_pid():
        return machine.succeed("cat ${uiPid}").strip()

    def no_zombie():
        out = machine.succeed("ps -o pid=,stat=,args= --ppid $(pgrep -x compositor) || true")
        assert not [l for l in out.splitlines() if l.split()[1].startswith("Z")], out

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    machine.wait_until_succeeds("test -S /run/user/1000/systemd/private", timeout=30)
    assert_agent("absent")

    # ── the probe holds the focus; the listener and the sidecar come up ──
    user("${startProbe}")
    machine.wait_until_succeeds(
        "su testuser -s /bin/sh -c '${asUser} swcmsg list-windows' | grep -qF focus-probe", timeout=20)
    probe = focused_id()
    assert probe is not None, user("swcmsg get-focused")

    user("systemctl --user start agent-sock")
    machine.wait_until_succeeds("test -S /run/user/1000/agentica/agent.sock", timeout=20)
    assert pixels("a0 d0 a0") == 0

    # ── claim through ui.pid ───────────────────────────────────────────
    user("systemctl --user start agentica-ui")
    wait_agent("hidden")
    first = sidecar_pid()
    assert user("systemctl --user show -p MainPID --value agentica-ui").strip() == first
    assert machine.succeed("stat -c %a ${uiPid}").strip() == "600"
    machine.succeed("test -z \"$(find /run/user/1000/agentica -name '*.tmp')\"")
    assert "focus-probe" in user("swcmsg list-windows")
    assert "agentica" not in user("swcmsg list-windows")

    # ── Super+A, a reply over the socket, Super+A ──────────────────────
    machine.send_key("meta_l-a")
    wait_agent("shown")

    # ── Super+2 under the view hides it first, then switches ──
    machine.send_key("meta_l-2")
    wait_agent("hidden")
    wait_workspace(2)
    machine.send_key("meta_l-1")
    wait_workspace(1)
    machine.send_key("meta_l-a")
    wait_agent("shown")

    machine.send_chars("hello\n")
    wait_pixels("a0 d0 a0")

    # ── Tab Tab to the transcript, Shift+Up selects the reply, Ctrl+C copies it ──
    machine.send_key("tab")
    machine.send_key("tab")
    machine.send_key("shift-up")
    machine.send_key("ctrl-c")
    machine.wait_until_succeeds(
        "journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service | grep -qF '[agentica-ui] copy 1 lines, 43 bytes'",
        timeout=20)
    # Back to the editor (transcript → editor) for the steps below; the selection stays.
    machine.send_key("tab")

    # ── the caret, a filled cell at TextArea.cursor while the editor is focused ──
    machine.send_chars("hi")
    wait_pixels("ff d7 00")

    # ── a bookmark names the reply's graph node ────────────────────────
    # The stand-in's `graph` after `done`: User 7000 `hello`, Assistant 7001 — as a delta
    # onto the empty snapshot `open` brought, so the root is read from the merged map.
    machine.succeed("head -1 /tmp/fake-agent.log | grep -qF '\"features\":[\"graph-delta\"]'")
    machine.wait_until_succeeds(
        "journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service | grep -qE 'link: graph [0-9]+ bytes, 2 nodes, delta$'",
        timeout=20)
    machine.sleep(1)
    machine.send_key("tab")
    machine.send_key("tab")
    machine.send_key("down")
    machine.send_chars("b")
    machine.wait_until_succeeds(
        "grep -qF '\"type\":\"bookmark\",\"name\":\"bookmark-1\",\"roots\":[7001]' /tmp/fake-agent.log", timeout=20)
    assert "graph: delta out of order" not in machine.succeed(
        "journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service"), "a delta in order was refused"

    # ── the Bookmarks root: `u` unmarks ────────────────────────────────
    # Rows: Connectors (the tree's cursor), anthropic, fake, Conversations, first, hello, Bookmarks, bookmark-1.
    # The focus is the transcript's: one Shift+Tab is the sidebar, Home the Connectors row.
    machine.sleep(1)
    machine.send_key("shift-tab")
    machine.send_key("home")
    for _ in range(7):
        machine.send_key("down")
    machine.send_chars("u")
    machine.wait_until_succeeds(
        "grep -qF '\"type\":\"unmark\",\"name\":\"bookmark-1\"' /tmp/fake-agent.log", timeout=20)
    # The tree's cursor back on Connectors (Home), the focus back on the editor.
    machine.send_key("home")
    machine.send_key("tab")
    machine.send_key("tab")

    # ── Left then Delete removes the 'b', Return submits "a" ─
    # The caret step above left "hi" unsubmitted in the editor; clear it first.
    machine.send_key("backspace")
    machine.send_key("backspace")
    machine.send_chars("ab")
    machine.send_key("left")
    machine.send_key("delete")
    machine.send_key("ret")
    machine.wait_until_succeeds(
        "grep -qE '\"type\":\"query\",\"id\":[0-9]+,\"text\":\"a\"' /tmp/fake-agent.log", timeout=20)

    # ── `graph` lines past 64 KiB and past 4 MiB, read for real ──
    def ui_journal():
        return machine.succeed("journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service")

    def fresh_dump():
        before = ui_journal().count("\n")
        machine.succeed(f"kill -USR1 {sidecar_pid()}")
        machine.sleep(1)
        return [l for l in ui_journal().splitlines()[before:] if l.startswith("[agentica-ui] text ")]

    def wait_dump(pred, what, tries=20):
        for _ in range(tries):
            rows = fresh_dump()
            if pred(rows):
                return rows
        assert False, f"{what}: {rows[-20:]}"

    # ── The repeat_info timerfd, proved with the guest's own wtype ──
    # The editor is empty after the submit above. `wtype -P a -s 1500 -p a` presses 'a',
    # holds it 1.5 s (wtype's own sleep between flags), then releases — one call, blocking
    # for the hold; strutlib's repeat timerfd (repeat_delay 600 ms, then 1000/repeat_rate ms,
    # off the compositor's KeyboardConfig.default 25/600) fires while the key is down and
    # stops on the release, so the editor should hold about 1 + (1500 - 600) / 40 ≈ 23
    # characters — comfortably inside [10, 40], which absorbs scheduling jitter.
    def input_row():
        rows = [l for l in fresh_dump() if l.startswith("[agentica-ui] text 19 ")]
        assert rows, rows
        return rows[-1][len("[agentica-ui] text 19 "):]

    user("wtype -P a -s 1500 -p a")
    held_text = input_row()
    held_count = held_text.count("a")
    assert 10 <= held_count <= 40, f"held 'a' for 1.5 s gave {held_count} characters: {held_text!r}"
    machine.sleep(1)
    released_count = input_row().count("a")
    assert released_count == held_count, \
        f"the repeat did not stop on release: {held_count} -> {released_count} characters 1 s after"
    print(f"agentica-window-vm-test: key repeat — held 'a' 1.5 s gave {held_count} characters, "
          f"unchanged ({released_count}) 1 s after release")
    machine.send_key("ctrl-u")
    for _ in range(10):
        cleared_text = input_row()
        if "a" not in cleared_text:
            break
        machine.sleep(1)
    else:
        assert False, f"Ctrl+U did not clear the repeat text: {cleared_text!r}"

    # Here, before a later step connects `anthropic`: the editor has the focus and a
    # query reaches the stand-in's hooks (under `anthropic` it answers "login needed").
    # biggraph: one 200 000-byte `graph` line listing conversation `big-conv`.
    machine.send_chars("biggraph\n")
    wait_dump(lambda rows: any("big-conv" in l for l in rows), "big-conv is in no dump")
    # hugegraph: one 4 194 305-byte `graph` line (1 byte over LineReader.MaxGraphLine),
    # then a normal `graph` with `"conversations":[]` — big-conv leaves the sidebar only
    # if the reader kept reading past the dropped line.
    machine.send_chars("hugegraph\n")
    wait_dump(lambda rows: any("conversation too large for the list" in l for l in rows)
              and not any("big-conv" in l for l in rows),
              "no graph-too-long status, or big-conv still listed")
    log = ui_journal()
    assert log.count("graph too long") == 1, [l for l in log.splitlines() if "too long" in l]
    assert "line too long" not in log
    # The next query is sent and answered.
    queries = log.count("[agentica-ui] request query ")
    machine.send_chars("afterhuge\n")
    machine.wait_until_succeeds(
        "grep -qE '\"type\":\"query\",\"id\":[0-9]+,\"text\":\"afterhuge\"' /tmp/fake-agent.log", timeout=20)
    assert ui_journal().count("[agentica-ui] request query ") == queries + 1
    wait_dump(lambda rows: any("afterhuge" in l for l in rows), "afterhuge is in no dump")

    # ── the sidebar tree: a connector's stats ──────────────────────────
    assert pixels("b0 e0 d0") == 0
    machine.send_key("tab")
    machine.send_key("down")
    machine.send_key("ret")
    wait_pixels("b0 e0 d0")

    # ── the Agents node: a session's transcript ────────────────────────
    # Rows: Connectors (Home), anthropic, fake, Conversations, first, hello, Bookmarks
    # (empty after the unmark), Agents, first, other.
    assert pixels("a0 d0 a0") == 0
    machine.send_key("home")
    for _ in range(9):
        machine.send_key("down")
    machine.send_key("ret")
    wait_pixels("b0 e0 d0", "-eq")
    wait_pixels("a0 d0 a0")

    # ── The conversation left for s-other is listed once ───────────────
    # The stand-in's `graph` of s-other lists the first session's conv (`c-s-fake`, titled
    # `hello`, its first query); every earlier `graph` named that conv, so the window's own
    # row (under the session's group) is the only one: no second, stored `hello` row.
    left_rows = [l[len("[agentica-ui] text 0 "):] for l in
                 wait_dump(lambda rows: any("fixture of s-other" in l for l in rows), "s-other's line is in no dump")
                 if l.startswith("[agentica-ui] text 0 ")]
    assert sum("hello" in l for l in left_rows) == 1, left_rows
    assert "    hello" in left_rows, left_rows

    # ── The `graph` lines from the queries above never hit the
    # 64 KiB line cap meant for `text` events ────────────────────────────
    assert "line too long" not in machine.succeed(
        "journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service")

    machine.send_key("meta_l-a")
    wait_agent("hidden")
    assert focused_id() == probe, user("swcmsg get-focused")
    wait_pixels("a0 d0 a0", "-eq")

    # ── The copied reply, read by real wl-paste in the session ──
    pasted = user("timeout 15 wl-paste --no-newline")
    assert pasted == "hello, we are not connected to an LLM yet..", repr(pasted)
    machine.wait_until_succeeds(
        f"su testuser -s /bin/sh -c '${asUser} swcmsg get-focused' | grep -qF '\"id\":{probe},'", timeout=20)

    # ── kill -9 while shown: absent, the overlay's line, the restart ───
    machine.send_key("meta_l-a")
    wait_agent("shown")
    machine.succeed(f"kill -9 {first}")
    wait_agent("absent")
    assert pixels("e0 80 80") == 0
    wait_pixels("e0 e0 e0", "-eq")
    machine.send_key("meta_l-a")
    wait_pixels("e0 80 80")
    wait_pixels("e0 e0 e0")
    assert_agent("absent")
    machine.send_key("esc")

    wait_agent("hidden", timeout=${toString (restartSec + 20)})
    assert sidecar_pid() != first
    machine.send_key("meta_l-a")
    wait_agent("shown")

    # ── The Status root — a drop and reconnect of agent.sock, within the
    # same (just-restarted) sidecar, notes both (operator decision 1, "Status/log") ──
    def dump_lines():
        out = machine.succeed(
            "journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service"
            " | grep '^\\[agentica-ui\\] text 0 ' | sed 's/^\\[agentica-ui\\] text 0 //' || true")
        return out.splitlines()

    def fresh_sidebar():
        before = len(dump_lines())
        machine.succeed(f"kill -USR1 {sidecar_pid()}")
        machine.sleep(1)
        return dump_lines()[before:]

    # This sidecar is fresh since the restart above: the tree's cursor is still on Connectors.
    first_rows = fresh_sidebar()
    connectors_at = next(i for i, l in enumerate(first_rows) if l.endswith(" Connectors"))
    status_at = next(i for i, l in enumerate(first_rows) if l.endswith(" Status"))
    machine.send_key("tab")
    machine.send_key("home")
    for _ in range(status_at - connectors_at):
        machine.send_key("down")
    machine.send_key("ret")

    user("systemctl --user restart agent-sock")
    machine.wait_until_succeeds(
        "journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service | grep -qF '[agentui] link: disconnected'",
        timeout=20)
    machine.wait_until_succeeds("test -S /run/user/1000/agentica/agent.sock", timeout=20)
    machine.wait_until_succeeds(
        "journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service | grep -cF '[agentui] link: socket' | grep -qE '^2$'",
        timeout=20)

    # The reconnect's own `logged` call can trail the socket a little: retry the dump.
    for _ in range(15):
        second_rows = fresh_sidebar()
        status_at2 = next(i for i, l in enumerate(second_rows) if l.endswith(" Status"))
        if "agent: connected" in second_rows[status_at2 + 1]:
            break
        machine.sleep(1)
    else:
        assert False, second_rows[status_at2:]
    assert "agent: not enabl" in second_rows[status_at2 + 2], second_rows[status_at2:]

    # ── This sidecar copies the reply too; the lock below must withdraw it ──
    second = sidecar_pid()
    second_log = f"journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service _PID={second}"
    # Sidebar → transcript → editor, a query, then editor → sidebar → transcript, Shift+Up, Ctrl+C.
    machine.send_key("tab")
    machine.send_key("tab")
    machine.send_chars("hello\n")
    machine.wait_until_succeeds(
        f"kill -USR1 {second}; sleep 1; {second_log} | grep -qE '^\\[agentica-ui\\] text [0-9]+ hello, we are not connected'",
        timeout=30)
    machine.send_key("tab")
    machine.send_key("tab")
    machine.send_key("shift-up")
    machine.send_key("ctrl-c")
    machine.wait_until_succeeds(f"{second_log} | grep -qF '[agentica-ui] copy 1 lines, 43 bytes'", timeout=20)
    # wl-paste's own surface takes the focus: read with the view hidden, as above, then show it again.
    machine.send_key("meta_l-a")
    wait_agent("hidden")
    pasted = user("timeout 15 wl-paste --no-newline")
    assert pasted == "hello, we are not connected to an LLM yet..", repr(pasted)
    machine.wait_until_succeeds(
        f"su testuser -s /bin/sh -c '${asUser} swcmsg get-focused' | grep -qF '\"id\":{probe},'", timeout=20)
    machine.send_key("meta_l-a")
    wait_agent("shown")

    # ── a lock hides the view, Super+A is a no-op under it ─────────────
    user("${startSwaylock}")
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qF 'session lock: locked'", timeout=20)
    wait_agent("hidden")
    machine.send_key("meta_l-a")
    machine.sleep(2)
    assert_agent("hidden")
    # The lock is cued to the sidecar's pid, which wipes (wipeOnLock defaults true).
    second = sidecar_pid()
    machine.wait_until_succeeds(
        f"journalctl -t compositor --no-pager -o cat | grep -qF 'lock: SIGHUP to agent view pid {second}'", timeout=20)
    machine.wait_until_succeeds(
        "journalctl --no-pager -o cat _SYSTEMD_USER_UNIT=agentica-ui.service | grep -qF '[agentica-ui] lock: wiped'",
        timeout=20)
    machine.succeed(f"kill -0 {second}")
    # The wipe took the clipboard with it; after the unlock nothing pastes the reply.
    machine.wait_until_succeeds(f"{second_log} | grep -qF '[agentica-ui] copy: cleared'", timeout=20)
    machine.succeed("pkill -USR1 swaylock")  # comm is the wrapper's, not exactly `swaylock`
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qF 'session lock: unlocked'", timeout=20)
    rc, pasted = machine.execute(
        f"su testuser -s /bin/sh -c {json.dumps('${asUser} timeout 15 wl-paste --no-newline 2>/dev/null')}")
    assert rc != 124, "wl-paste hung after the unlock"
    assert rc != 0 or pasted == "", (rc, pasted)
    assert "hello, we are not connected to an LLM yet.." not in pasted, repr(pasted)

    # ── The wiped map takes the next delta: no resync, no 'out of order' ──
    # The stand-in never saw the lock, so its next delta's base is the seq the wipe forgot.
    agent_lines = int(machine.succeed("wc -l < /tmp/fake-agent.log").strip())
    wiped_at = ui_journal().count("\n")
    machine.send_key("meta_l-a")
    wait_agent("shown")
    # The copy step left the transcript focused; Tab is the editor.
    machine.send_key("tab")
    machine.send_chars("afterlock\n")
    machine.wait_until_succeeds(
        "tail -n +%d /tmp/fake-agent.log | grep -qE '\"type\":\"query\",\"id\":[0-9]+,\"text\":\"afterlock\"'" % (agent_lines + 1),
        timeout=20)
    def wiped_reply():
        machine.succeed(f"kill -USR1 {second}")
        machine.sleep(1)
        after = ui_journal().splitlines()[wiped_at:]
        return (any(l.endswith(" nodes, delta") and "link: graph" in l for l in after)
                and any(l.startswith("[agentica-ui] text ") and "hello, we are not connected" in l for l in after))
    for _ in range(20):
        if wiped_reply():
            break
    else:
        assert False, ui_journal().splitlines()[wiped_at:]
    journal = ui_journal()
    after_wipe = journal[journal.index("[agentica-ui] lock: wiped"):]
    assert "graph: delta out of order" not in after_wipe, "the wiped map refused a delta"
    machine.fail("grep -qF '\"id\":-6' /tmp/fake-agent.log")

    # ── nothing left behind ────────────────────────────────────────────
    no_zombie()
    machine.succeed("pgrep -x compositor")
    user("systemctl --user stop agentica-ui")
    machine.wait_until_fails("test -e ${uiPid}", timeout=20)
    wait_agent("absent")
    no_zombie()
  '';
}
