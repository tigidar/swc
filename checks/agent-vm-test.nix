{ pkgs, compositorPackage, swcmsgPackage, ... }:

# The agent supervisor with a real compositor, child process and
# pipes in a NixOS VM. `agent` in /etc/swc/config.json runs
# checks/fake-agent.sh (bash; answers every query with the stub's text).
# Checks: no child before the first query; the reply is rastered in the agent
# colour; Escape on the open overlay with a query in flight writes `cancel`;
# `kill -9` of the child mid-query → "agent exited (status 137)", the next
# query respawns; the fourth kill inside 60 s → "agent restart limit" (three
# restarts allowed); no <defunct> child of the compositor at any point.
#
# Node `sockmachine`: `agent` without `command` connects to
# /run/user/1000/agentica/agent.sock, where a `socat UNIX-LISTEN:…,fork
# EXEC:fake-agent.sh` system unit stands in for the agentica harness unit.
# Checks: no connection before the first query, the reply rastered, no agent
# child; `systemctl kill` of the listener mid-query → "agent unavailable
# (connection closed)" and an error line, the next query reconnects; the
# fourth failure inside 60 s → "agent restart limit" and no fifth connect;
# `swcmsg exit` (swc-lock-before-sleep's path) runs `agent.wipeCommand`.
#
# Node `machine` after the limit (Escape lifts it): a child that closes
# stdout and lingers does not stop the event loop. `swcmsg get-status` round
# trips stay under 250 ms while it lives 400 ms more, and while one that ignores
# SIGTERM runs out the 500 ms budget and is SIGKILLed. Each exit reaches the
# chat once. A query during a pending reap gets its answer: the old pid's notice
# does not end it. Two pending reaps both end. `swcmsg exit` with one pending
# exits cleanly.
#
# Node `machine`: a `flood` query writes endlessly, no pause. One
# read per callback keeps `get-status` round-tripping and `systemctl stop`
# responsive while it runs; `kill -9` of the flooding child is still reported
# and reaped.
#
# Node `machine`: a `stream` query (3000 deltas at about 100/s, overlay
# open). The compositor's CPU over the stream, less the idle CPU for the same
# time, comes from /proc/<pid>/stat. The last delta waits on a gate, so its
# pixels are counted against the screen before it. The flood's largest
# `get-status` round trip is measured too.

let
  fakeAgent = ./fake-agent.sh;

  systemConfig = pkgs.writeText "swc-config.json" (builtins.toJSON {
    agent = {
      command = [ "${pkgs.bash}/bin/bash" "${fakeAgent}" ];
      env = { FAKE_AGENT_TAG = "agent-vm-test"; FAKE_AGENT_GATE = "/tmp/fake-agent-gate"; };
    };
  });

  agentSock = "/run/user/1000/agentica/agent.sock";
  wipeMarker = "/tmp/agent-wipes";

  socketConfig = pkgs.writeText "swc-config-socket.json" (builtins.toJSON {
    # No `command`: the socket defaults to $XDG_RUNTIME_DIR/agentica/agent.sock.
    agent.wipeCommand = [ "${pkgs.bash}/bin/bash" "-c" "echo wiped >> ${wipeMarker}" ];
  });

  # The stand-in for the real agentica-harness.socket/.service
  # units. logind mounts /run/user/1000 at session start, so the
  # directory is made here, after the compositor's session is up.
  listener = pkgs.writeShellScript "agent-sock-listener" ''
    mkdir -p -m 700 /run/user/1000/agentica
    export FAKE_AGENT_TAG=agent-vm-test-socket
    exec ${pkgs.socat}/bin/socat "UNIX-LISTEN:${agentSock},fork,unlink-early,mode=600" \
      "EXEC:${pkgs.bash}/bin/bash ${fakeAgent}"
  '';

  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    exec ${compositorPackage}/bin/compositor
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

  # `swcmsg get-status` round trips in ms, one per line, for 1.2 s,
  # with `swcmsg chat $1` sent 50 ms in. One script, so the query is inside the
  # loop's window whatever `su` costs.
  roundTrips = pkgs.writeShellScript "round-trips" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils ]}
    (
      end=$(( $(date +%s%N) + 1200000000 ))
      while t0=$(date +%s%N); [ "$t0" -lt "$end" ]; do
        ${swcmsg} get-status > /dev/null
        echo $(( ($(date +%s%N) - t0) / 1000000 ))
      done
    ) &
    sleep 0.05
    ${swcmsg} chat "$1" > /dev/null
    wait
  '';

  # `timeout 5 swcmsg get-status` in a loop for 15 s while a flood
  # query runs; counts by exit code, so one read per callback is checked
  # without relying on wall-clock assertions inside this script itself.
  # `largest_ms` is the largest of those round trips.
  floodCheck = pkgs.writeShellScript "flood-check" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils ]}
    rc0=0
    rc124=0
    other=0
    largest_ms=0
    end=$(( $(date +%s%N) + 15000000000 ))
    while t0=$(date +%s%N); [ "$t0" -lt "$end" ]; do
      timeout 5 ${swcmsg} get-status > /dev/null 2>&1
      rc=$?
      ms=$(( ($(date +%s%N) - t0) / 1000000 ))
      if [ "$ms" -gt "$largest_ms" ]; then largest_ms=$ms; fi
      if [ "$rc" -eq 0 ]; then rc0=$((rc0 + 1))
      elif [ "$rc" -eq 124 ]; then rc124=$((rc124 + 1))
      else other=$((other + 1))
      fi
    done
    echo "rc0=$rc0 rc124=$rc124 other=$other largest_ms=$largest_ms"
  '';

  # Pixels of colour $1 ("rr gg bb") on the whole screen.
  colourPixels = pkgs.writeShellScript "colour-pixels" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils pkgs.gnugrep pkgs.grim ]}
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    ppm=$(mktemp)
    grim -t ppm "$ppm"
    header=$(head -n 3 "$ppm" | wc -c)
    tail -c +$((header + 1)) "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $1$" || true
    rm -f "$ppm"
  '';

  # The VM both nodes share; `config` is /etc/swc/config.json, `extra` a module.
  node = config: extra: { pkgs, ... }: {
    imports = [ extra ];

    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      swcmsgPackage
      pkgs.procps
    ];

    environment.etc."swc/config.json".source = config;

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
    };

    systemd.tmpfiles.rules = [ "d /run/user/1000 0700 testuser testuser -" ];

    security.pam.services.compositor = {
      startSession = true;
    };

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
        # PAMName moves the process into a logind session scope, so the log
        # is queried by identifier, not by unit.
        SyslogIdentifier = "compositor";
      };
    };
  };
in
pkgs.testers.runNixOSTest {
  name = "agent-vm-test";

  nodes.machine = node systemConfig { };

  nodes.sockmachine = node socketConfig {
    systemd.services.agent-sock = {
      description = "agent.sock stand-in (socat + fake-agent.sh)";
      serviceConfig = {
        ExecStart = listener;
        User = "testuser";
        SyslogIdentifier = "fake-agent";
      };
    };
  };

  testScript = ''
    import json
    import re

    def swc_log(m=machine):
        return m.succeed("journalctl -t compositor --no-pager -o cat")

    def wait_log(needle, count=1, m=machine, ident="compositor", timeout=20):
        m.wait_until_succeeds(
            f"test $(journalctl -t {ident} --no-pager -o cat | grep -cF {json.dumps(needle)}) -ge {count}", timeout=timeout)

    def chat(text, m=machine):
        r = m.succeed(f"su - testuser -c '${swcmsg} chat {text}'")
        assert '"type":"ok"' in r, r

    def pixels(colour, m=machine):
        return int(m.succeed(f"su - testuser -c '${colourPixels} \"{colour}\"'").strip())

    def wait_pixels(colour, more_than, m=machine):
        m.wait_until_succeeds(
            f"test $(su - testuser -c '${colourPixels} \"{colour}\"') -gt {more_than}", timeout=20)
        return pixels(colour, m)

    def no_zombie():
        out = machine.succeed("ps -o pid=,stat=,args= --ppid $(pgrep -x compositor) || true")
        assert not [l for l in out.splitlines() if l.split()[1].startswith("Z")], out
        return out

    def agent_pid():
        return machine.succeed("pgrep -f -P $(pgrep -x compositor) fake-agent.sh").strip()

    start_all()
    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    wait_log("config: agent ${pkgs.bash}/bin/bash ${fakeAgent}")

    # ── spawned on the first query, not at start-up ─────────────────────
    machine.fail("pgrep -f fake-agent.sh")
    assert pixels("a0 d0 a0") == 0
    chat("hello")
    wait_log("fake-agent: query 0")
    agent_px = wait_pixels("a0 d0 a0", 0)
    out = swc_log()
    assert out.count("[agent] spawned pid") == 1, out
    assert "tag=agent-vm-test" in out, out
    no_zombie()

    # ── Escape with a query in flight writes `cancel` ───────────────────
    chat("hang")
    wait_log("fake-agent: hanging on 1")
    machine.send_key("esc")
    wait_log("fake-agent: cancel 1")

    # ── kill -9 mid-query: reported, reaped, respawned; 4th kill → limit ─
    err_px = pixels("e0 80 80")
    query_id = 2
    for kill in range(1, 5):
        chat("hang")
        wait_log(f"fake-agent: hanging on {query_id}")
        pid = agent_pid()
        machine.succeed(f"kill -9 {pid}")
        wait_log(f"[agent] pid {pid}: agent exited (status 137)")
        err_px = wait_pixels("e0 80 80", err_px)
        no_zombie()
        # Kills 1-3: the next `hang` respawns (spawn count 1 + kill).
        query_id += 1
    out = swc_log()
    assert out.count("[agent] spawned pid") == 4, out
    assert out.count("agent exited (status 137)") == 4, out

    chat("after-limit")
    wait_log("[agent] agent restart limit")
    err_px = wait_pixels("e0 80 80", err_px)
    machine.fail("pgrep -f fake-agent.sh")
    out = swc_log()
    assert out.count("[agent] spawned pid") == 4, out
    no_zombie()
    machine.succeed("pgrep -x compositor")

    # ══ The reap is off the event loop ═════════════════════════════════════
    def close_overlay():
        # Closing the overlay lifts the restart limit; the transcript leaves the screen.
        machine.send_key("esc")
        machine.wait_until_succeeds(
            "test $(su - testuser -c '${colourPixels} \"e0 80 80\"') -eq 0", timeout=20)

    def lingering(nth):
        # The pid of the nth `lingering pid N` line, 1-based, once it is there.
        wait_log("fake-agent: lingering pid", count=nth)
        return [l for l in swc_log().splitlines() if "fake-agent: lingering pid" in l][nth - 1].split()[-1]

    def round_trips(query):
        out = machine.succeed(f"su - testuser -c '${roundTrips} {query}'")
        rtts = [int(x) for x in out.split() if x.isdigit()]
        print(f"{query}: {len(rtts)} get-status round trips, largest {max(rtts)} ms: {rtts}")
        return rtts

    # ── closes stdout, lives 400 ms more: the loop keeps running ────────
    close_overlay()
    rtts = round_trips("linger")
    pid = lingering(1)
    wait_log(f"[agent] pid {pid}: agent exited (status 0)")
    wait_pixels("e0 80 80", 0)
    out = swc_log()
    assert out.count(f"[agent] pid {pid}: agent exited") == 1, out
    assert f"[agent] pid {pid} closed stdout" not in out, out
    no_zombie()
    assert max(rtts) < 250, rtts

    # ── ignores SIGTERM, outlives the budget: SIGKILL, gone ─────────────
    close_overlay()
    rtts = round_trips("linger-term")
    pid = lingering(2)
    wait_log(f"[agent] pid {pid} closed stdout but is still running; killing it")
    wait_log(f"[agent] pid {pid}: agent exited (status 137)")
    machine.fail("pgrep -f fake-agent.sh")
    out = swc_log()
    assert out.count(f"[agent] pid {pid}: agent exited") == 1, out
    no_zombie()
    assert max(rtts) < 250, rtts

    # ── a query during the pending reap: a new child, its answer kept ───
    close_overlay()
    px = pixels("a0 d0 a0")
    machine.succeed("su - testuser -c '${swcmsg} chat linger-term; sleep 0.1; ${swcmsg} chat slow'")
    pid = lingering(3)
    wait_log(f"[agent] pid {pid}: agent exited (status 137)")
    wait_pixels("a0 d0 a0", px)
    out = swc_log()
    assert out.index("[agent] spawned pid", out.index(f"fake-agent: lingering pid {pid}")) < out.index(f"[agent] pid {pid} closed stdout"), out
    assert out.count(f"[agent] pid {pid}: agent exited") == 1, out
    no_zombie()

    # ── two pending reaps: the live child, then the one the next query spawns ─
    close_overlay()
    machine.succeed("su - testuser -c '${swcmsg} chat linger-term; sleep 0.1; ${swcmsg} chat linger-term'")
    first = lingering(4)
    second = lingering(5)
    assert first != second
    for p in (first, second):
        wait_log(f"[agent] pid {p}: agent exited (status 137)")
    out = swc_log()
    for p in (first, second):
        assert out.count(f"[agent] pid {p}: agent exited") == 1, out
    machine.fail("pgrep -f fake-agent.sh")
    no_zombie()

    # ══ A streamed answer costs one raster per frame ═══════════════════════
    def cpu_and_time():
        # utime + stime in seconds (CLK_TCK 100), and the clock at the same read.
        out = machine.succeed("cat /proc/$(pgrep -x compositor)/stat; date +%s.%N")
        stat, now = out.strip().rsplit("\n", 1)
        fields = stat.rsplit(")", 1)[1].split()
        return (int(fields[11]) + int(fields[12])) / 100, float(now)

    close_overlay()
    cpu0, t0 = cpu_and_time()
    machine.sleep(10)
    cpu1, t1 = cpu_and_time()
    idle_rate = (cpu1 - cpu0) / (t1 - t0)
    print(f"idle: {cpu1 - cpu0:.2f} s CPU in {t1 - t0:.2f} s")

    cpu0, t0 = cpu_and_time()
    chat("stream")
    wait_log("fake-agent: stream last", timeout=180)
    cpu1, t1 = cpu_and_time()
    net = (cpu1 - cpu0) - idle_rate * (t1 - t0)
    print(f"stream: {cpu1 - cpu0:.2f} s CPU in {t1 - t0:.2f} s, less idle {net:.2f} s")
    # A third of the unfixed binary's 14.82 s, measured by this scenario.
    assert net <= 14.82 / 3, net

    # The last delta fills the last row: 2999 deltas leave 72 of its 80 cells.
    machine.sleep(1)
    px = pixels("a0 d0 a0")
    machine.succeed("touch /tmp/fake-agent-gate.stream")
    wait_log("fake-agent: stream done")
    last_px = wait_pixels("a0 d0 a0", px)
    print(f"last delta: agent pixels {px} to {last_px}")

    # ══ A flooding agent gives the loop back ═══════════════════════════════
    close_overlay()
    chat("flood")
    wait_log("fake-agent: flood")
    out = machine.succeed("su - testuser -c '${floodCheck}'")
    print(f"flood: {out.strip()}")
    assert "rc124=0" in out, out
    rc0_match = re.search(r"rc0=(\d+)", out)
    assert rc0_match is not None, out
    rc0 = int(rc0_match.group(1))
    assert rc0 >= 3, out
    largest_match = re.search(r"largest_ms=(\d+)", out)
    assert largest_match is not None, out
    assert int(largest_match.group(1)) < 500, out
    pid = agent_pid()
    machine.succeed(f"kill -9 {pid}")
    machine.succeed("su - testuser -c '${swcmsg} get-status'")
    wait_log(f"[agent] pid {pid}: agent exited (status 137)")
    no_zombie()
    chat("flood")
    wait_log("fake-agent: flood", count=2)
    t0 = int(machine.succeed("date +%s%N").strip())
    machine.succeed("systemctl stop compositor")
    t1 = int(machine.succeed("date +%s%N").strip())
    elapsed = (t1 - t0) / 1e9
    print(f"stop: {elapsed:.2f} s")
    assert elapsed < 5, elapsed
    assert machine.succeed("systemctl is-active compositor || true").strip() == "inactive"
    machine.succeed("systemctl start compositor")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)

    # ── exit with a reap pending: the timer goes, the compositor exits clean ─
    close_overlay()
    machine.succeed("su - testuser -c '${swcmsg} chat linger; sleep 0.05; ${swcmsg} exit'")
    machine.wait_until_fails("pgrep -x compositor", timeout=20)
    pid = lingering(6)
    out = swc_log()
    assert f"[agent] shutdown: SIGTERM to pending pid {pid}" in out, out
    assert "Result=success" in machine.succeed("systemctl show -p Result compositor")

    # ══ The socket variant — socat stands in for agentica-harness ══
    s = sockmachine
    s.wait_for_unit("multi-user.target")
    s.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    wait_log("config: agent socket ${agentSock}", m=s)
    s.succeed("systemctl start agent-sock")
    s.wait_until_succeeds("test -S ${agentSock}", timeout=20)

    # ── connected on the first query, not at start-up; no child ────────
    assert "[agent] connected to" not in swc_log(s)
    assert pixels("a0 d0 a0", s) == 0
    chat("hello", s)
    wait_log("fake-agent: query 0", m=s, ident="fake-agent")
    agent_px = wait_pixels("a0 d0 a0", 0, s)
    out = swc_log(s)
    assert out.count("[agent] connected to ${agentSock}") == 1, out
    assert "[agent] spawned pid" not in out, out
    s.fail("pgrep -f -P $(pgrep -x compositor) fake-agent.sh")

    # ── listener killed mid-query: transcript line, next query reconnects;
    #    the 4th failure in 60 s → restart limit (3 reconnects allowed) ──
    err_px = pixels("e0 80 80", s)
    query_id = 1
    for kill in range(1, 5):
        chat("hang", s)
        wait_log(f"fake-agent: hanging on {query_id}", m=s, ident="fake-agent")
        s.succeed("systemctl kill agent-sock")
        wait_log("[agent] ${agentSock}: agent unavailable (connection closed)", count=kill, m=s)
        err_px = wait_pixels("e0 80 80", err_px, s)
        s.succeed("systemctl restart agent-sock")
        s.wait_until_succeeds("test -S ${agentSock}", timeout=20)
        query_id += 1
    out = swc_log(s)
    assert out.count("[agent] connected to ${agentSock}") == 4, out

    chat("after-limit", s)
    wait_log("[agent] agent restart limit", m=s)
    err_px = wait_pixels("e0 80 80", err_px, s)
    out = swc_log(s)
    assert out.count("[agent] connected to ${agentSock}") == 4, out
    s.succeed("pgrep -x compositor")

    # ── session end (swc-lock-before-sleep's `swcmsg exit`) wipes ───────
    s.fail("test -e ${wipeMarker}")
    s.succeed("su - testuser -c '${swcmsg} exit'")
    s.wait_until_fails("pgrep -x compositor", timeout=20)
    # No `shutdown: closing` here: past the limit no connection is open
    # (agent-test checks the close on exit).
    s.wait_until_succeeds("grep -qx wiped ${wipeMarker}", timeout=20)
  '';
}
