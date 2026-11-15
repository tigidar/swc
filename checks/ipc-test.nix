{ pkgs, compositorPackage, swcmsgPackage, ... }:

let
  # journalctl -u compositor is unreliable for the stalled-
  # subscriber matrix's own lagging/caught-up lines in some environments
  # (observed: it carries only systemd's own unit bookkeeping, none of the
  # compositor's own stderr), so the launcher also tees stderr to a plain
  # file the test script can grep directly. `set -o pipefail` keeps
  # Restart=on-failure working: without it, bash's own exit code would be
  # `tee`'s (always 0), hiding a compositor crash from systemd.
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    set -o pipefail
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export COMPOSITOR_AUTOSTART=1
    export COMPOSITOR_TERM="${pkgs.foot}/bin/foot"
    # The list-windows-past-64-KiB step opens plain Wayland
    # toplevels (deco-client) rather than foot; deco-client unconditionally
    # binds the seat's pointer, which the headless backend otherwise offers
    # with no capability — compositor-test.nix sets the same variable for
    # the same reason.
    export SWC_VIRTUAL_INPUT=1
    ${compositorPackage}/bin/compositor 2>&1 | tee /tmp/compositor-ipc.log
  '';

  # Helper script that runs swcmsg with the right env
  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

  # One command line in two writes, 300 ms apart, with the socket
  # kept open past the second write so the reply reaches socat's stdout.
  ipcTwoWrites = pkgs.writeShellScript "ipc-two-writes" ''
    (printf '{"cmd":"get-'; sleep 0.3; printf 'status"}\n'; sleep 0.3) \
      | ${pkgs.socat}/bin/socat - UNIX-CONNECT:/run/user/1000/swc.sock
  '';

  # No newline at all, then EOF on the write side.
  ipcNoNewline = pkgs.writeShellScript "ipc-no-newline" ''
    printf '{"cmd":"get-status"}' \
      | ${pkgs.socat}/bin/socat - UNIX-CONNECT:/run/user/1000/swc.sock
  '';

  # Connects to swc-ro.sock as root (uid 0, the compositor runs as
  # uid 1000) — root bypasses the socket's 0600 mode, so this is the only way
  # on a single-uid host to exercise the peer-uid rejection (which raises
  # an alarm). The server closes before reading, so the write can fail
  # with EPIPE; `exit 0` keeps that from failing the check — the assertion is
  # on the reply and the log, not this script's own exit status.
  ipcForeignUid = pkgs.writeShellScript "ipc-foreign-uid" ''
    printf '{"cmd":"get-status"}\n' \
      | ${pkgs.socat}/bin/socat -t 2 - UNIX-CONNECT:/run/user/1000/swc-ro.sock
    exit 0
  '';

  # One subscriber whose receive buffer is shrunk to 4096 bytes
  # (deterministic stall regardless of the host's default socket buffer
  # size), `n` malformed one-shot commands (each an alarm frame), 900
  # switch-workspace one-shot commands (each a status frame), a drain, six
  # more switch-workspace commands, a second drain. Every byte read back is
  # checked to parse as JSON — a tear joins two frames on one line.
  ipcStalledSubscriberPy = pkgs.writeText "ipc-stalled-subscriber.py" ''
    import json
    import socket
    import sys

    sock_path = sys.argv[1]
    n = int(sys.argv[2])


    def connect():
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        s.connect(sock_path)
        return s


    def one_shot(payload):
        s = connect()
        s.sendall(payload)
        s.settimeout(5)
        try:
            while s.recv(4096):
                pass
        except socket.timeout:
            pass
        s.close()


    def drain(sock, idle_timeout=1.0):
        sock.settimeout(idle_timeout)
        buf = b""
        while True:
            try:
                chunk = sock.recv(65536)
            except socket.timeout:
                break
            if not chunk:
                break
            buf += chunk
        return buf


    sub = connect()
    sub.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4096)
    sub.sendall(b'{"cmd":"subscribe"}\n')
    sub.settimeout(5)
    first = b""
    while not first.endswith(b"\n"):
        first += sub.recv(4096)

    for _ in range(n):
        one_shot(b'{"cmd":"nope"}\n')

    for i in range(900):
        workspace = (i % 9) + 1
        one_shot('{{"cmd":"switch-workspace","workspace":{}}}\n'.format(workspace).encode())

    drained1 = drain(sub)

    for i in range(6):
        workspace = (i % 9) + 1
        one_shot('{{"cmd":"switch-workspace","workspace":{}}}\n'.format(workspace).encode())

    drained2 = drain(sub)
    sub.close()

    lines = [l for l in (first + drained1 + drained2).split(b"\n") if l]
    bad = 0
    for line in lines:
        try:
            json.loads(line)
        except Exception:
            bad += 1

    print("n={} lines={} bad={}".format(n, len(lines), bad))
    sys.exit(0 if bad == 0 else 1)
  '';

  ipcStalledSubscriber = pkgs.writeShellScript "ipc-stalled-subscriber" ''
    exec ${pkgs.python3}/bin/python3 ${ipcStalledSubscriberPy} "$@"
  '';

  # The same stall, then one more command to workspace 7, no read for
  # 3 s (the CPU of swc in that time), a drain with no later command, 2 s, a
  # second drain, 3 s more for the CPU after the catch-up. Mode `alarms` stalls on
  # 900 malformed commands instead, so only alarm frames drop. Prints the values
  # as JSON; the test script asserts on them.
  ipcCatchUpPy = pkgs.writeText "ipc-catch-up.py" ''
    import json
    import os
    import socket
    import sys
    import time

    sock_path = sys.argv[1]
    pid = sys.argv[2]
    mode = sys.argv[3]


    def cpu_seconds():
        with open("/proc/{}/stat".format(pid)) as f:
            fields = f.read().rsplit(")", 1)[1].split()
        return (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")


    def cpu_over_3s():
        cpu_before = cpu_seconds()
        time.sleep(3)
        return round(cpu_seconds() - cpu_before, 2)


    def connect():
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        s.connect(sock_path)
        return s


    def one_shot(payload):
        s = connect()
        s.sendall(payload)
        s.settimeout(5)
        reply = b""
        try:
            while True:
                chunk = s.recv(4096)
                if not chunk:
                    break
                reply += chunk
        except socket.timeout:
            pass
        s.close()
        return reply


    def switch(workspace):
        one_shot('{{"cmd":"switch-workspace","workspace":{}}}\n'.format(workspace).encode())


    def drain(sock, idle_timeout=1.0):
        sock.settimeout(idle_timeout)
        buf = b""
        while True:
            try:
                chunk = sock.recv(65536)
            except socket.timeout:
                break
            if not chunk:
                break
            buf += chunk
        return buf


    sub = connect()
    sub.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4096)
    sub.sendall(b'{"cmd":"subscribe"}\n')
    sub.settimeout(5)
    first = b""
    while not first.endswith(b"\n"):
        first += sub.recv(4096)

    if mode == "alarms":
        for _ in range(900):
            one_shot(b'{"cmd":"nope"}\n')
    else:
        for i in range(900):
            switch((i % 9) + 1)
        switch(7)

    stalled_cpu = cpu_over_3s()

    drained1 = drain(sub)
    time.sleep(2)
    drained2 = drain(sub)
    drained_cpu = cpu_over_3s()
    status = json.loads(one_shot(b'{"cmd":"get-status"}\n'))
    sub.close()

    lines = [l for l in (first + drained1 + drained2).split(b"\n") if l]
    frames = []
    bad = 0
    for line in lines:
        try:
            frames.append(json.loads(line))
        except Exception:
            bad += 1

    print(json.dumps({
        "lines": len(lines),
        "bad": bad,
        "second_drain_bytes": len(drained2),
        "status_frames": sum(1 for f in frames if f.get("type") == "status"),
        "last_frame_workspace": frames[-1].get("outputs", [{}])[0].get("activeWorkspace"),
        "get_status_workspace": status["outputs"][0]["activeWorkspace"],
        "stalled_cpu_seconds": stalled_cpu,
        "drained_cpu_seconds": drained_cpu,
    }))
  '';

  ipcCatchUp = pkgs.writeShellScript "ipc-catch-up" ''
    exec ${pkgs.python3}/bin/python3 ${ipcCatchUpPy} "$@"
  '';

  # `count` connections to one socket, each with `payload` (a partial
  # line, or nothing), held until each reads EOF. The connect timeout is set
  # first: a blocking connect hangs for ever once the backlog is full. Writes
  # `<out>.phase1` after the first second (or, with a pid, after 3 s of CPU and
  # `accept` log-line samples), then `<out>` once every socket is closed or the
  # budget ends. Times are seconds from before the first connect.
  ipcHoldPy = pkgs.writeText "ipc-hold.py" ''
    import json
    import os
    import select
    import socket
    import sys
    import time

    sock_path = sys.argv[1]
    count = int(sys.argv[2])
    payload = sys.argv[3].encode()
    out_path = sys.argv[4]
    budget = float(sys.argv[5])
    pid = sys.argv[6] if len(sys.argv) > 6 else None


    def cpu_seconds():
        with open("/proc/{}/stat".format(pid)) as f:
            fields = f.read().rsplit(")", 1)[1].split()
        return (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")


    def accept_lines():
        with open("/tmp/compositor-ipc.log", "rb") as f:
            return sum(1 for line in f if b"accept" in line)


    def publish(path, value):
        with open(path + ".tmp", "w") as f:
            json.dump(value, f)
        os.rename(path + ".tmp", path)


    result = {}
    if pid is not None:
        cpu_before = cpu_seconds()
        time.sleep(3)
        result["idle_cpu_seconds"] = round(cpu_seconds() - cpu_before, 2)
        lines_before = accept_lines()

    t0 = time.monotonic()
    held = []
    failed = 0
    for _ in range(count):
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        # A socket with a timeout is non-blocking, so a full backlog gives
        # EAGAIN at once. With a pid the backlog is meant to fill: that counts
        # as failed. Else the compositor drains it: try again.
        s.settimeout(2.0)
        try:
            while True:
                try:
                    s.connect(sock_path)
                    break
                except BlockingIOError:
                    if pid is not None or time.monotonic() - t0 > 1.0:
                        raise
                    time.sleep(0.005)
            if payload:
                s.sendall(payload)
        except OSError:
            failed += 1
            s.close()
            continue
        held.append(s)
    connected = len(held)

    result.update(connected=connected, failed=failed)
    if pid is not None:
        cpu_before = cpu_seconds()
        time.sleep(3)
        result["cpu_seconds"] = round(cpu_seconds() - cpu_before, 2)
        result["accept_lines"] = accept_lines() - lines_before
        result["fds"] = len(os.listdir("/proc/{}/fd".format(pid)))


    def reap(until):
        eofs = []
        while held and time.monotonic() < until:
            ready, _, _ = select.select(held, [], [], until - time.monotonic())
            for s in ready:
                try:
                    data = s.recv(4096)
                except OSError:
                    data = b""
                if not data:
                    s.close()
                    held.remove(s)
                    eofs.append(round(time.monotonic() - t0, 2))
        return eofs


    at_once = reap(t0 + 1.0) if pid is None else []
    result["eof_at_once"] = len(at_once)
    result["open"] = len(held)
    publish(out_path + ".phase1", result)

    late = reap(t0 + budget)
    result["late_eofs"] = len(late)
    result["first_late_eof"] = late[0] if late else None
    result["last_late_eof"] = late[-1] if late else None
    result["open"] = len(held)
    publish(out_path, result)
  '';

  ipcHold = pkgs.writeShellScript "ipc-hold" ''
    exec ${pkgs.python3}/bin/python3 ${ipcHoldPy} "$@"
  '';

  # A subscriber that connects before a spawn and stays open
  # across the compositor's exit. EOF (not a timeout) on its read is the
  # proof that a spawned child did not keep a copy of swc.sock's accepted
  # fd open after swc itself exited.
  ipcSubscriberHoldPy = pkgs.writeText "ipc-subscriber-hold.py" ''
    import socket
    import sys

    sock_path = sys.argv[1]
    out_path = sys.argv[2]
    budget = float(sys.argv[3])

    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.connect(sock_path)
    s.sendall(b'{"cmd":"subscribe"}\n')
    s.settimeout(budget)
    first = b""
    while not first.endswith(b"\n"):
        first += s.recv(4096)

    # Earlier IPC commands (e.g. a window still closing) can still push a
    # status/alarm frame well after the subscribe ack; drain any number of
    # those — not what this check times — until the real EOF on swc's own
    # exit, or the whole budget elapses with no more data at all.
    s.settimeout(budget)
    outcome = "TIMEOUT"
    while True:
        try:
            data = s.recv(4096)
        except socket.timeout:
            break
        if data == b"":
            outcome = "EOF"
            break

    with open(out_path, "w") as f:
        f.write(outcome + "\n")
    s.close()
  '';

  ipcSubscriberHold = pkgs.writeShellScript "ipc-subscriber-hold" ''
    exec ${pkgs.python3}/bin/python3 ${ipcSubscriberHoldPy} "$@"
  '';

  # A script spawned through swcmsg, to capture what the spawned
  # process inherited from the compositor (SIGPIPE disposition, fds) before
  # settling into a long sleep. `exec`'d into the sleep so the pid captured
  # at the top names the sleeping process too, letting the test confirm it
  # survives the compositor's own exit.
  ipcSpawnIntrospect = pkgs.writeShellScript "ipc-spawn-introspect" ''
    {
      echo "PID $$"
      cat /proc/self/status
      echo "---"
      ls -l /proc/self/fd
    } > /tmp/spawn-introspect.txt
    exec sleep 60
  '';

  # A plain Wayland toplevel with a caller-chosen title, to grow
  # `list-windows`' reply past 64 KiB (title + app id per window). Same
  # protocol glue as compositor-test.nix's `decoClient`; duplicated rather
  # than shared — this ticket's Bound is `checks/ipc-test.nix` alone.
  ipcXdgShellXml = "${pkgs.wayland-protocols}/share/wayland-protocols/stable/xdg-shell/xdg-shell.xml";
  ipcDecoXml = "${pkgs.wayland-protocols}/share/wayland-protocols/unstable/xdg-decoration/xdg-decoration-unstable-v1.xml";
  ipcVptrXml = "${pkgs.wlr-protocols}/share/wlr-protocols/unstable/wlr-virtual-pointer-unstable-v1.xml";

  ipcDecoClient = pkgs.runCommandCC "deco-client" {
    nativeBuildInputs = [ pkgs.pkg-config pkgs.wayland-scanner ];
    buildInputs = [ pkgs.wayland ];
  } ''
    mkdir -p $out/bin gen
    for x in ${ipcXdgShellXml} ${ipcDecoXml} ${ipcVptrXml}; do
      n=$(basename $x .xml)
      wayland-scanner client-header $x gen/$n-client-protocol.h
      wayland-scanner private-code $x gen/$n-protocol.c
    done
    cc -o $out/bin/deco-client ${./deco-client.c} gen/*-protocol.c \
      -Igen $(pkg-config --cflags --libs wayland-client)
  '';

  ipcStartDecoClient = pkgs.writeShellScript "ipc-start-deco-client" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    name="$1"; shift
    ${pkgs.util-linux}/bin/setsid ${ipcDecoClient}/bin/deco-client "$@" > /tmp/$name.out 2>&1 &
  '';
in
pkgs.testers.runNixOSTest {
  name = "ipc-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      swcmsgPackage
      pkgs.foot
      pkgs.wayland-utils
    ];

    fonts.packages = [ pkgs.dejavu_fonts ];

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
      after = [ "systemd-user-sessions.service" ];
      conflicts = [ "getty@tty1.service" ];
      wantedBy = [ "graphical.target" ];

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
        Restart = "on-failure";
        RestartSec = "1";
      };
    };

    systemd.targets.graphical = {
      wantedBy = [ "multi-user.target" ];
    };
  };

  testScript = ''
    machine.wait_for_unit("multi-user.target")
    machine.sleep(5)

    # Verify compositor and IPC socket are running
    machine.succeed("pgrep compositor")
    machine.succeed("test -S /run/user/1000/wayland-0")
    machine.succeed("test -S /run/user/1000/swc.sock")
    machine.log("Compositor and IPC socket are up")

    # ── IPC: a command line split across two writes ────────────────
    # Both read the teed log; the journal has no compositor stderr
    # in this check, so a count taken there is always 0.
    def ipc_log_count(pattern):
        return int(machine.succeed(f"grep -c '{pattern}' /tmp/compositor-ipc.log || true").strip())

    def parse_errors():
        return ipc_log_count("kind=ipc-parse-error")

    def log_alarms():
        return machine.succeed("grep ALARM /tmp/compositor-ipc.log || true")

    # ── IPC: capability tiers proved in the packaged VM ────────────────────
    # The dev-shell headless checks (ipc-tiers-test.sh, ipc-alarm-test.sh)
    # cover spawn/switch-workspace and the alarm line format on the Mill
    # build; this proves the same seam in the Nix-packaged binaries and
    # runtime-dir sockets, every Privileged command (not just spawn), and
    # the peer-uid rejection, which a single-uid dev host cannot exercise.
    for sock in ["swc.sock", "swc-ctl.sock", "swc-ro.sock"]:
        mode = machine.succeed(f"stat -c %a /run/user/1000/{sock}").strip()
        assert mode == "600", f"{sock} mode is {mode}, not 600"
    machine.log("all three tier sockets exist, mode 600")

    def denied_count():
        return ipc_log_count("kind=ipc-denied")

    # Every Privileged command, on each of the two lower-tier sockets.
    privileged_calls = [
        ("swc-ro.sock", "observe", "spawn touch /tmp/tier-1", "spawn"),
        ("swc-ro.sock", "observe", "exit", "exit"),
        ("swc-ro.sock", "observe", "set-idle-timeout 0", "set-idle-timeout"),
        ("swc-ro.sock", "observe", "set-screen-off-timeout 0", "set-screen-off-timeout"),
        ("swc-ctl.sock", "control", "spawn touch /tmp/tier-2", "spawn"),
        ("swc-ctl.sock", "control", "exit", "exit"),
        ("swc-ctl.sock", "control", "set-idle-timeout 0", "set-idle-timeout"),
        ("swc-ctl.sock", "control", "set-screen-off-timeout 0", "set-screen-off-timeout"),
    ]
    before_denied = denied_count()
    for sock, tier, argline, cmd_name in privileged_calls:
        rc, output = machine.execute(f"su - testuser -c '${swcmsg} --socket {sock} {argline}'")
        assert rc == 1, f"{argline} on {sock}: rc={rc} output={output}"
        assert '"type":"denied"' in output, f"{argline} on {sock}: {output}"
        assert f'"command":"{cmd_name}"' in output, f"{argline} on {sock}: {output}"
        assert '"required":"privileged"' in output, f"{argline} on {sock}: {output}"
        assert f'"tier":"{tier}"' in output, f"{argline} on {sock}: {output}"
        machine.log(f"{argline} denied on {sock}: {output}")

    machine.succeed("pgrep -x compositor")
    status, _ = machine.execute("ls /tmp/tier-* 2>/dev/null")
    assert status != 0, "a Privileged spawn denied on a lower tier still created /tmp/tier-*"
    new_denied = denied_count() - before_denied
    assert new_denied == 8, f"expected 8 new ipc-denied ALARM lines, got {new_denied}: {log_alarms()}"
    denied_pattern = r"^\[ipc\] ALARM kind=ipc-denied socket=swc-(ro|ctl)\.sock granted=(observe|control) pid=[0-9]+ cmd=(spawn|exit|set-idle-timeout|set-screen-off-timeout) required=privileged$"
    exact = machine.succeed(f"grep -c -E '{denied_pattern}' /tmp/compositor-ipc.log || true").strip()
    assert exact == "8", f"8 exactly-matching denial ALARM lines expected, got {exact}: {log_alarms()}"
    machine.log("all 8 Privileged-on-lower-tier denials alarmed, exact line format")

    # The same command admitted at Privileged. idleTimeoutMs defaults to 0
    # (compositorLauncher above sets no SWC_IDLE_TIMEOUT) and nothing before
    # this point changed it, so 0 is the value read before; restored after.
    idle_before = 0
    rc, output = machine.execute("su - testuser -c '${swcmsg} --socket swc.sock set-idle-timeout 0'")
    assert rc == 0, f"set-idle-timeout 0 on swc.sock: rc={rc} output={output}"
    assert '"type":"ok"' in output, f"set-idle-timeout 0 on swc.sock: {output}"
    assert '"tier":"privileged"' in output, f"set-idle-timeout 0 on swc.sock: {output}"
    machine.log(f"set-idle-timeout 0 admitted on swc.sock: {output}")
    machine.succeed(f"su - testuser -c '${swcmsg} --socket swc.sock set-idle-timeout {idle_before}'")

    output = machine.succeed("su - testuser -c '${swcmsg} --socket swc-ro.sock get-status'")
    assert '"tier":"observe"' in output, f"get-status on swc-ro.sock: {output}"
    machine.log(f"get-status on swc-ro.sock: {output}")

    # A foreign uid (root, uid 0; the compositor runs as uid 1000) is
    # rejected before any reply.
    before_peer_uid = ipc_log_count("kind=ipc-peer-uid")
    output = machine.succeed("${ipcForeignUid}")
    assert '"type":"status"' not in output, f"root peer got a reply instead of being rejected: {output}"
    new_peer_uid = ipc_log_count("kind=ipc-peer-uid") - before_peer_uid
    assert new_peer_uid == 1, f"expected 1 new ipc-peer-uid ALARM line, got {new_peer_uid}: {log_alarms()}"
    peer_uid_pattern = r"^\[ipc\] ALARM kind=ipc-peer-uid socket=swc-ro\.sock granted=observe pid=[0-9]+ detail=uid=0$"
    peer_uid_line = machine.succeed(f"grep -E '{peer_uid_pattern}' /tmp/compositor-ipc.log").strip()
    machine.log(f"foreign uid rejected: {peer_uid_line}")

    before = parse_errors()
    rc, output = machine.execute("su - testuser -c '${ipcTwoWrites}' 2>&1")
    assert '"type":"status"' in output, f"two writes: rc={rc} output={output} log={log_alarms()}"
    assert parse_errors() == before, f"two writes raised ipc-parse-error: {log_alarms()}"
    machine.log(f"command in two writes: {output}")
    machine.sleep(1)
    assert parse_errors() == before, f"two writes raised ipc-parse-error, late: {log_alarms()}"

    rc, output = machine.execute("su - testuser -c '${ipcNoNewline}' 2>&1")
    assert '"type":"status"' in output, f"no newline then EOF: rc={rc} output={output} log={log_alarms()}"
    assert parse_errors() == before, f"no newline then EOF raised ipc-parse-error: {log_alarms()}"
    machine.log(f"no newline then EOF: {output}")
    machine.sleep(1)
    assert parse_errors() == before, f"no newline then EOF raised ipc-parse-error, late: {log_alarms()}"

    # ── IPC: all fds used, the listener pauses ─────────────────────────────
    import json

    def hold(socket_file, count, payload, out, budget, pid=""):
        machine.succeed(f"rm -f {out} {out}.phase1")
        machine.execute(
            f"su - testuser -c '${ipcHold} /run/user/1000/{socket_file} {count} \"{payload}\" {out} {budget} {pid}' > {out}.log 2>&1 &"
        )

    def hold_result(path, budget):
        machine.wait_until_succeeds(f"test -s {path}", timeout=budget)
        return json.loads(machine.succeed(f"cat {path}"))

    def ipc_fds(pid):
        return int(machine.succeed(f"ls /proc/{pid}/fd | wc -l").strip())

    compositor_pid = machine.succeed("pgrep -x compositor").strip()
    assert compositor_pid.isdigit(), f"one compositor process expected: {compositor_pid!r}"
    open_before = ipc_fds(compositor_pid)
    nofile_before = machine.succeed(
        f"${pkgs.util-linux}/bin/prlimit --pid {compositor_pid} --nofile --output SOFT,HARD --noheadings"
    ).split()
    nofile_low = open_before + 8
    machine.succeed(f"${pkgs.util-linux}/bin/prlimit --pid {compositor_pid} --nofile={nofile_low}:{nofile_low}")

    # A client uses two fds (its source holds a dup), so the 8 free fds hold 4
    # clients per 5 s round, and the 21 held connections need about 31 s.
    hold("swc.sock", 40, "{partial", "/tmp/hold-b.json", 50, compositor_pid)
    phase = hold_result("/tmp/hold-b.json.phase1", 20)
    machine.log(f"scenario b, 3 s with all fds used: {phase}")
    assert phase["failed"] > 0, f"the backlog did not fill, so the fds were not all used: {phase}"
    assert phase["cpu_seconds"] < 0.5, f"CPU over 3 s with all fds used: {phase}"
    assert 1 <= phase["accept_lines"] <= 2, f"accept log lines over 3 s: {phase}"

    final = hold_result("/tmp/hold-b.json", 60)
    machine.log(f"scenario b, after the deadlines: {final}")
    assert final["open"] == 0, f"connections with a partial line still open: {final}"
    output = machine.succeed("su - testuser -c 'timeout 5 ${swcmsg} get-status'")
    assert '"type":"status"' in output, f"get-status after the deadlines: {output}"
    open_after = ipc_fds(compositor_pid)
    assert open_after <= open_before + 1, f"compositor fds: {open_before} before, {open_after} after"
    machine.succeed(
        f"${pkgs.util-linux}/bin/prlimit --pid {compositor_pid} --nofile={nofile_before[0]}:{nofile_before[1]}"
    )

    # ── IPC: 64 clients per socket file, 5 s to a line ──────────────────────
    refusing_before = ipc_log_count("swc.sock: 64 clients, refusing")
    ended_before = ipc_log_count("swc.sock: below 64 clients")
    deadline_before = ipc_log_count("swc.sock: pid [0-9]*: no complete line")
    hold("swc.sock", 70, "", "/tmp/hold-a.json", 15)
    phase = hold_result("/tmp/hold-a.json.phase1", 5)
    machine.log(f"scenario a, first second: {phase}")
    assert phase["connected"] == 70, f"70 connects expected: {phase}"
    assert phase["eof_at_once"] == 6, f"6 refused connections expected: {phase}"
    assert phase["open"] == 64, f"64 open connections expected: {phase}"
    assert ipc_log_count("swc.sock: 64 clients, refusing") - refusing_before == 1, "one refusal line expected"
    output = machine.succeed("su - testuser -c 'timeout 3 ${swcmsg} --socket swc-ro.sock get-status'")
    assert '"type":"status"' in output, f"get-status over swc-ro.sock with swc.sock at the cap: {output}"
    machine.log(f"get-status over swc-ro.sock with swc.sock at the cap: {output}")

    final = hold_result("/tmp/hold-a.json", 20)
    machine.log(f"scenario a, after the deadlines: {final}")
    assert final["open"] == 0 and final["late_eofs"] == 64, f"64 deadline closes expected: {final}"
    assert final["first_late_eof"] >= 4.5, f"closed before the deadline: {final}"
    assert final["last_late_eof"] <= 6.0, f"closed after 6 s: {final}"
    assert ipc_log_count("swc.sock: pid [0-9]*: no complete line") - deadline_before == 64, "64 deadline lines expected"
    assert ipc_log_count("swc.sock: below 64 clients") - ended_before == 1, "one end-of-refusal line expected"
    output = machine.succeed("su - testuser -c 'timeout 5 ${swcmsg} get-status'")
    assert '"type":"status"' in output, f"get-status after the deadlines: {output}"

    # ── IPC: a stalled subscriber must not get a torn frame ────────────────
    # journalctl -u compositor is unreliable here for this fast matrix (it
    # has shown only systemd's own unit bookkeeping, none of the
    # compositor's own stderr); the launcher also tees stderr to a plain
    # file, which this section greps directly instead.
    def lagging_lines():
        return ipc_log_count("subscriber.*lagging")

    def caught_up_lines():
        return ipc_log_count("subscriber.*caught up")

    def subscriber_log():
        return machine.succeed("grep subscriber /tmp/compositor-ipc.log || true")

    for n in range(8):
        before_parse_errors = parse_errors()
        before_lagging = lagging_lines()
        before_caught_up = caught_up_lines()
        rc, output = machine.execute(
            "su - testuser -c '${ipcStalledSubscriber} /run/user/1000/swc.sock %d' 2>&1" % n
        )
        machine.sleep(1)
        assert rc == 0, f"stalled subscriber n={n}: rc={rc} output={output}"
        new_parse_errors = parse_errors() - before_parse_errors
        assert new_parse_errors == n, f"stalled subscriber n={n}: {new_parse_errors} new ipc-parse-error alarms, expected {n}"
        if n > 0:
            # The alarm's detail is the error clause plus the sent
            # line (`{"cmd":"nope"}`), not jsoniter's hex-dump table.
            parse_error_line = machine.succeed(
                "grep '^\\[ipc\\] ALARM kind=ipc-parse-error' /tmp/compositor-ipc.log | tail -1"
            ).strip()
            assert "+--" not in parse_error_line, f"stalled subscriber n={n}: ipc-parse-error line still has the hex-dump border: {parse_error_line}"
            assert '{"cmd":"nope"}' in parse_error_line, f"stalled subscriber n={n}: ipc-parse-error line is missing the sent text: {parse_error_line}"
        new_lagging = lagging_lines() - before_lagging
        assert new_lagging == 1, f"stalled subscriber n={n}: {new_lagging} new lagging lines, expected 1: {subscriber_log()}"
        new_caught_up = caught_up_lines() - before_caught_up
        assert new_caught_up == 1, f"stalled subscriber n={n}: {new_caught_up} new caught-up lines, expected 1: {subscriber_log()}"
        machine.log(f"stalled subscriber n={n}: {output}")

    output = machine.succeed("su - testuser -c '${swcmsg} get-status'")
    assert '"type":"status"' in output, f"get-status after stalled-subscriber matrix: {output}"
    machine.log(f"get-status after stalled-subscriber matrix: {output}")

    # ── IPC: a drained subscriber gets the current status ──────────────────
    before_lagging = lagging_lines()
    before_caught_up = caught_up_lines()
    before_partial = ipc_log_count("subscriber.*closed: partial frame")
    output = machine.succeed(
        f"su - testuser -c '${ipcCatchUp} /run/user/1000/swc.sock {compositor_pid} status' 2>&1"
    )
    machine.log(f"subscriber catch-up: {output}")
    catch_up = json.loads(output)
    assert catch_up["bad"] == 0, f"unparsable lines: {catch_up}"
    assert catch_up["last_frame_workspace"] == catch_up["get_status_workspace"] == 7, f"last frame and get-status: {catch_up}"
    assert catch_up["stalled_cpu_seconds"] < 0.5, f"CPU over 3 s with a stalled subscriber: {catch_up}"
    new_lagging = lagging_lines() - before_lagging
    new_caught_up = caught_up_lines() - before_caught_up
    new_partial = ipc_log_count("subscriber.*closed: partial frame") - before_partial
    machine.log(f"subscriber catch-up: {new_lagging} lagging, {new_caught_up} caught up, {new_partial} partial-frame closes")
    assert new_lagging == 1, f"{new_lagging} new lagging lines, expected 1: {subscriber_log()}"
    assert new_caught_up == 1, f"{new_caught_up} new caught-up lines, expected 1: {subscriber_log()}"
    assert new_partial == 0, f"{new_partial} partial-frame closes, expected 0: {subscriber_log()}"
    assert catch_up["drained_cpu_seconds"] < 0.5, f"CPU over 3 s after the catch-up: {catch_up}"

    # Only alarm frames dropped: no frame on writable, and the lag still ends.
    before_lagging = lagging_lines()
    before_caught_up = caught_up_lines()
    output = machine.succeed(
        f"su - testuser -c '${ipcCatchUp} /run/user/1000/swc.sock {compositor_pid} alarms' 2>&1"
    )
    machine.log(f"subscriber catch-up, alarms only: {output}")
    catch_up = json.loads(output)
    assert catch_up["bad"] == 0, f"unparsable lines: {catch_up}"
    assert catch_up["status_frames"] == 1, f"only the subscribe reply is a status frame: {catch_up}"
    assert catch_up["drained_cpu_seconds"] < 0.5, f"CPU over 3 s after the lag ended: {catch_up}"
    new_lagging = lagging_lines() - before_lagging
    new_caught_up = caught_up_lines() - before_caught_up
    assert new_lagging == 1, f"alarms only: {new_lagging} new lagging lines, expected 1: {subscriber_log()}"
    assert new_caught_up == 1, f"alarms only: {new_caught_up} new caught-up lines, expected 1: {subscriber_log()}"

    # The matrix's switch-workspace commands leave the active workspace
    # wherever the last one landed; later checks assume the auto-started
    # foot terminal's workspace (1) is focused.
    machine.succeed("su - testuser -c '${swcmsg} switch-workspace 1'")

    # ── IPC: swcmsg has a 10 s connect/write/reply deadline ─────────────────
    # A SIGSTOPped compositor answers neither connect nor reply: swcmsg must
    # give up at 10 s with "no reply" and rc 1, not hang for ever. SIGCONT
    # runs in `finally` on every path (a failed assert here must not leave
    # the compositor stopped for the rest of the test, or even its own
    # `swcmsg exit` at the end would hang).
    import time as _deadline_time

    sub_out = "/tmp/sub-deadline.out"
    machine.succeed(f"rm -f {sub_out}")
    machine.execute(f"su - testuser -c '${swcmsg} subscribe' > {sub_out} 2>&1 &")
    machine.wait_until_succeeds(f"test -s {sub_out}", timeout=5)

    try:
        machine.succeed(f"kill -STOP {compositor_pid}")

        t0 = _deadline_time.monotonic()
        rc, _ = machine.execute(
            "su - testuser -c 'timeout 15 ${swcmsg} get-status' 2>/tmp/get-status-deadline.err"
        )
        elapsed = _deadline_time.monotonic() - t0
        stderr = machine.succeed("cat /tmp/get-status-deadline.err")
        machine.log(f"get-status under SIGSTOP: rc={rc} elapsed={elapsed:.2f}s stderr={stderr!r}")
        assert rc == 1, f"get-status under SIGSTOP: rc={rc}"
        assert "no reply" in stderr, f"get-status under SIGSTOP stderr: {stderr!r}"
        assert 9 <= elapsed <= 12, f"get-status under SIGSTOP elapsed: {elapsed:.2f}s"

        t0 = _deadline_time.monotonic()
        rc, _ = machine.execute(
            "su - testuser -c 'timeout 15 ${swcmsg} reload-config' 2>/tmp/reload-deadline.err"
        )
        elapsed = _deadline_time.monotonic() - t0
        stderr = machine.succeed("cat /tmp/reload-deadline.err")
        machine.log(f"reload-config under SIGSTOP: rc={rc} elapsed={elapsed:.2f}s stderr={stderr!r}")
        assert rc == 1, f"reload-config under SIGSTOP: rc={rc}"
        assert "no reply" in stderr, f"reload-config under SIGSTOP stderr: {stderr!r}"
        assert 9 <= elapsed <= 12, f"reload-config under SIGSTOP elapsed: {elapsed:.2f}s"

        sub_lines = int(machine.succeed(f"wc -l < {sub_out}").strip())
        assert sub_lines == 1, f"subscriber got a frame while the compositor was stopped: {sub_lines} lines"
    finally:
        machine.succeed(f"kill -CONT {compositor_pid}")

    output = machine.succeed("su - testuser -c '${swcmsg} get-status'")
    assert '"type":"status"' in output, f"get-status after SIGCONT: {output}"
    machine.log(f"get-status after SIGCONT: {output}")

    # The subscriber opened before the STOP must still be the one answering:
    # a changed workspace gives it its next frame.
    machine.succeed("su - testuser -c '${swcmsg} switch-workspace 3'")
    machine.wait_until_succeeds(f"test $(wc -l < {sub_out}) -ge 2", timeout=5)
    machine.log(f"subscriber frame after SIGCONT: {machine.succeed(f'cat {sub_out}')}")
    machine.execute("pkill -u testuser -f 'swcmsg subscribe'")
    machine.succeed("su - testuser -c '${swcmsg} switch-workspace 1'")

    # ── IPC: list-windows ──────────────────────────────────────────
    # The auto-started foot terminal should appear
    machine.succeed("pgrep foot")
    output = machine.succeed("su - testuser -c '${swcmsg} list-windows'")
    assert '"type":"windows-listed"' in output, f"Expected windows-listed response, got: {output}"
    assert '"mapped":true' in output, f"Expected at least one mapped window, got: {output}"
    machine.log(f"list-windows: {output}")

    # ── IPC: get-focused ───────────────────────────────────────────
    output = machine.succeed("su - testuser -c '${swcmsg} get-focused'")
    assert '"type":"focused-window"' in output, f"Expected focused-window response, got: {output}"
    assert '"id":' in output, f"Expected an id field, got: {output}"
    machine.log(f"get-focused: {output}")

    # ── IPC: spawn a second terminal ───────────────────────────────
    machine.succeed("su - testuser -c '${swcmsg} spawn ${pkgs.foot}/bin/foot'")
    machine.sleep(2)

    # Verify two foot processes and two windows
    output = machine.succeed("su - testuser -c '${swcmsg} list-windows'")
    # Count mapped windows
    parsed = json.loads(output)
    mapped = [w for w in parsed.get("windows", []) if w.get("mapped")]
    assert len(mapped) >= 2, f"Expected >= 2 mapped windows, got {len(mapped)}: {output}"
    machine.log(f"After spawn, {len(mapped)} mapped windows")

    # ── IPC: layout set-master-ratio ───────────────────────────────
    output = machine.succeed("su - testuser -c '${swcmsg} layout set-master-ratio 0.7'")
    assert '"type":"ok"' in output, f"Expected ok response, got: {output}"
    machine.log("set-master-ratio 0.7: ok")

    # ── IPC: layout set-master-count ───────────────────────────────
    output = machine.succeed("su - testuser -c '${swcmsg} layout set-master-count 2'")
    assert '"type":"ok"' in output, f"Expected ok response, got: {output}"
    machine.log("set-master-count 2: ok")

    # ── IPC: close-focused ─────────────────────────────────────────
    output = machine.succeed("su - testuser -c '${swcmsg} close-focused'")
    assert '"type":"ok"' in output, f"Expected ok response, got: {output}"
    machine.sleep(1)
    machine.log("close-focused: ok")

    # ── IPC: a spawned process gets FD_CLOEXEC sockets and SIG_DFL
    # SIGPIPE, and a subscriber sees EOF when swc exits even with the
    # spawned child still alive ─────────────────────────────────────
    machine.execute(
        "su - testuser -c '${ipcSubscriberHold} /run/user/1000/swc.sock /tmp/sub-eof.txt 20' > /tmp/sub-hold.log 2>&1 &"
    )
    machine.sleep(1)

    machine.succeed("rm -f /tmp/spawn-introspect.txt")
    output = machine.succeed("su - testuser -c '${swcmsg} spawn ${ipcSpawnIntrospect}'")
    assert '"type":"ok"' in output, f"spawn introspect script: {output}"
    machine.sleep(1)

    introspect = machine.succeed("cat /tmp/spawn-introspect.txt")
    machine.log(f"spawned process pid/SigIgn/fds:\n{introspect}")

    pid_line = next(l for l in introspect.splitlines() if l.startswith("PID "))
    spawned_pid = pid_line.split()[1]

    sigign_line = next(l for l in introspect.splitlines() if l.startswith("SigIgn:"))
    sigign = int(sigign_line.split()[1], 16)
    assert sigign & 0x1000 == 0, f"SIGPIPE (bit 13) still ignored in spawned process: {sigign_line}"

    leaked_sockets = []
    leaked_other = []
    for line in introspect.splitlines():
        parts = line.split()
        if "->" not in parts:
            continue
        arrow = parts.index("->")
        fd_name = parts[arrow - 1]
        target = " ".join(parts[arrow + 1 :])
        if not fd_name.isdigit() or int(fd_name) < 3:
            continue
        if target.startswith("socket:"):
            leaked_sockets.append((fd_name, target))
        else:
            leaked_other.append((fd_name, target))
    assert not leaked_sockets, f"spawned process inherited socket fd(s): {leaked_sockets}; full fd list: {introspect}"
    if leaked_other:
        machine.log(f"spawned process has non-socket leaked fd(s) (not fixed by this ticket): {leaked_other}")

    # ── IPC: 20 spawns leave no <defunct> intermediate ──
    # The double fork's middle process is reaped with WNOHANG from a wl
    # timer, not a blocking waitpid on the loop: within 2 s of the last
    # spawn no zombie has the compositor as its parent, and the loop answers.
    machine.succeed(
        "su - testuser -c 'for i in $(seq 20); do ${swcmsg} spawn ${pkgs.coreutils}/bin/true || exit 1; done'"
    )
    zombie_cmd = (
        f"${pkgs.procps}/bin/ps -o stat=,ppid= -e"
        f" | ${pkgs.gawk}/bin/awk -v p={compositor_pid} '$2==p && $1 ~ /Z/' | wc -l"
    )
    import time as _time

    zombie_deadline = _time.time() + 2.0
    zombies = machine.succeed(zombie_cmd).strip()
    while zombies != "0" and _time.time() < zombie_deadline:
        _time.sleep(0.1)
        zombies = machine.succeed(zombie_cmd).strip()
    assert zombies == "0", f"{zombies} <defunct> children of compositor pid {compositor_pid} 2 s after 20 spawns"
    output = machine.succeed("su - testuser -c '${swcmsg} get-status'")
    assert '"type":"status"' in output, f"get-status after 20 spawns: {output}"
    machine.log(f"20 spawns: 0 zombies under pid {compositor_pid}; get-status replies")

    # ── IPC: list-windows reply past 64 KiB ─────────────────────────
    # 20 toplevels with a 4000-byte title: `list-windows` echoes title +
    # app id per window, so this reply crosses the old fixed 64 KiB swcmsg
    # buffer well before 20 windows (`swcmsg: reply truncated`, rc 1). Not
    # 4096: libwayland hard-caps one wire message at 4096 bytes total, and
    # `xdg_toplevel.set_title`'s own header+length-prefix overhead means a
    # 4096-byte title alone already exceeds it (measured: the client's
    # `wl_display_dispatch` returns -1 with "message length 4112 exceeds
    # 4096" and the window never maps) — 4000 leaves headroom and still
    # sums past 64 KiB over 20 windows (measured: 82 371 bytes).
    long_title = "t" * 4000
    for i in range(20):
        machine.succeed(
            f"su - testuser -c '${ipcStartDecoClient} longtitle{i} window {long_title} nobind --app-id longtitle{i}'"
        )
    machine.sleep(3)
    rc, output = machine.execute("su - testuser -c '${swcmsg} list-windows'")
    byte_count = len(output.encode())
    assert rc == 0, f"list-windows rc {rc} after 20 long-title windows ({byte_count} bytes): {output[:200]}"
    assert byte_count > 65536, f"list-windows reply only {byte_count} bytes, expected > 65536"
    parsed = json.loads(output)
    long_titled = [w for w in parsed.get("windows", []) if w.get("mapped")]
    assert len(long_titled) >= 20, f"expected >= 20 mapped windows, got {len(long_titled)}: {byte_count} bytes"
    machine.log(f"list-windows past 64 KiB: {byte_count} bytes, {len(long_titled)} mapped windows")

    # ── IPC: exit ──────────────────────────────────────────────────
    machine.succeed("su - testuser -c '${swcmsg} exit'")
    exit_deadline = _time.time() + 3.0
    sub_result = ""
    while _time.time() < exit_deadline:
        rc, out = machine.execute("cat /tmp/sub-eof.txt 2>/dev/null")
        sub_result = out.strip()
        if rc == 0 and sub_result:
            break
        _time.sleep(0.2)
    assert sub_result == "EOF", f"subscriber did not see EOF within 3s of exit: {sub_result!r}"
    machine.log(f"subscriber EOF result after exit: {sub_result}")

    machine.sleep(2)

    # Compositor should have terminated
    status, _ = machine.execute("pgrep compositor")
    assert status != 0, "Compositor should have exited after IPC exit command"
    machine.log("IPC exit confirmed — compositor terminated")

    status, _ = machine.execute(f"kill -0 {spawned_pid}")
    assert status == 0, f"spawned child pid {spawned_pid} did not survive swc's exit"
    machine.log(f"spawned child pid {spawned_pid} still alive after swc exit")

    machine.log("All IPC tests passed!")
  '';
}
