{ pkgs, compositorPackage, swcmsgPackage, ... }:

# A connector plugged into a running session (`Virtual-2`, the
# second virtio-gpu output): `get-status` round trips stay under 250 ms over
# its 1 s off wait, and an output destroyed during the wait is never brought up.
# With both outputs up, the agent view shown on Virtual-1 (stand-in:
# `agentui.command` = a deco-client window with app_id
# `agentica`) keeps the pointer: a virtual-pointer motion onto a client on
# Virtual-2 enters nothing, a click there hides the view first.

let
  # The round-trip client: one `get-status` per connection for argv[1] seconds; the
  # round trips in ms, one per line, land in argv[2] by a rename when the loop ends.
  roundTripClient = pkgs.writeText "round-trip-client.py" ''
    import os
    import socket
    import sys
    import time

    end = time.monotonic() + float(sys.argv[1])
    rtts = []
    while time.monotonic() < end:
        t0 = time.monotonic()
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        s.connect("/run/user/1000/swc.sock")
        s.sendall(b'{"cmd":"get-status"}\n')
        reply = b""
        while not reply.endswith(b"\n"):
            chunk = s.recv(65536)
            if not chunk:
                break
            reply += chunk
        s.close()
        assert reply.endswith(b"\n"), reply
        rtts.append((time.monotonic() - t0) * 1000)
        time.sleep(0.005)
    with open(sys.argv[2] + ".tmp", "w") as f:
        f.writelines(f"{r:.1f}\n" for r in rtts)
    os.rename(sys.argv[2] + ".tmp", sys.argv[2])
  '';

  roundTripBg = pkgs.writeShellScript "round-trip-bg" ''
    setsid ${pkgs.python3}/bin/python3 ${roundTripClient} "$1" "$2" > /tmp/round-trip-client.log 2>&1 < /dev/null &
  '';

  # One `list-outputs` reply on stdout.
  listOutputs = pkgs.writeText "list-outputs.py" ''
    import socket

    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.connect("/run/user/1000/swc.sock")
    s.sendall(b'{"cmd":"list-outputs"}\n')
    reply = b""
    while not reply.endswith(b"\n"):
        chunk = s.recv(65536)
        if not chunk:
            break
        reply += chunk
    print(reply.decode())
  '';

  # focus-cue-test's client — a window that logs ENTER/BUTTON, and
  # the `zwlr_virtual_pointer_v1` driver (`ptr`).
  xdgShellXml = "${pkgs.wayland-protocols}/share/wayland-protocols/stable/xdg-shell/xdg-shell.xml";
  decoXml = "${pkgs.wayland-protocols}/share/wayland-protocols/unstable/xdg-decoration/xdg-decoration-unstable-v1.xml";
  vptrXml = "${pkgs.wlr-protocols}/share/wlr-protocols/unstable/wlr-virtual-pointer-unstable-v1.xml";

  decoClient = pkgs.runCommandCC "deco-client" {
    nativeBuildInputs = [ pkgs.pkg-config pkgs.wayland-scanner ];
    buildInputs = [ pkgs.wayland ];
  } ''
    mkdir -p $out/bin gen
    for x in ${xdgShellXml} ${decoXml} ${vptrXml}; do
      n=$(basename $x .xml)
      wayland-scanner client-header $x gen/$n-client-protocol.h
      wayland-scanner private-code $x gen/$n-protocol.c
    done
    cc -o $out/bin/deco-client ${./deco-client.c} gen/*-protocol.c \
      -Igen $(pkg-config --cflags --libs wayland-client)
  '';

  # The agent view stand-in: `exec` keeps the pid the compositor spawned.
  agentView = pkgs.writeShellScript "agent-view-stand-in" ''
    exec ${decoClient}/bin/deco-client window agentview nobind --app-id agentica > /tmp/agentview.out 2>&1
  '';

  startClient = pkgs.writeShellScript "start-deco-client" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    name="$1"; shift
    ${pkgs.util-linux}/bin/setsid ${decoClient}/bin/deco-client "$@" > /tmp/$name.out 2>&1 &
  '';

  decoClientFg = pkgs.writeShellScript "deco-client-fg" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    exec ${decoClient}/bin/deco-client "$@"
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=debug
    export SWC_VIRTUAL_INPUT=1
    export COMPOSITOR_AUTOSTART=1
    export COMPOSITOR_TERM="${pkgs.foot}/bin/foot"
    exec ${compositorPackage}/bin/compositor
  '';
in
pkgs.testers.runNixOSTest {
  name = "compositor-vm";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci,max_outputs=2"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      pkgs.foot
      pkgs.wayland-utils
    ];

    fonts.packages = [ pkgs.dejavu_fonts ];

    services.udev.extraRules = ''
      ACTION=="change", SUBSYSTEM=="drm", ENV{SYNTH_ARG_HOTPLUG}=="1", ENV{HOTPLUG}="1"
    '';

    # The start-up cycle runs on the path before the flag.
    environment.etc."swc/config.json".text = builtins.toJSON {
      startupScreenCycle = true;
      screenCycleOffSeconds = 1;
      agentui = { command = [ "${agentView}" ]; };
    };

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
    };

    systemd.tmpfiles.rules = [ "d /run/user/1000 0700 testuser testuser -" ];

    # Minimal PAM config (avoids broken pam_lastlog2 in test VM)
    security.pam.services.compositor = {
      startSession = true;  # creates logind session
    };

    # Compositor as a display-manager-like service on tty1
    systemd.services.compositor = {
      description = "Scala Compositor";
      after = [ "systemd-user-sessions.service" ];
      conflicts = [ "getty@tty1.service" ];
      wantedBy = [ "graphical.target" ];

      serviceConfig = {
        ExecStart = compositorLauncher;
        User = "testuser";

        # Attach to real VT for DRM session via logind
        TTYPath = "/dev/tty1";
        TTYReset = "yes";
        TTYVHangup = "yes";
        TTYVTDisallocate = "yes";
        StandardInput = "tty-force";
        StandardOutput = "journal";
        StandardError = "journal";

        # Custom PAM creates a logind session without faulty modules
        PAMName = "compositor";

        Restart = "on-failure";
        RestartSec = "1";
      };
    };

    # Need graphical.target for wantedBy
    systemd.targets.graphical = {
      wantedBy = [ "multi-user.target" ];
    };
  };

  testScript = ''
    machine.wait_for_unit("multi-user.target")
    machine.sleep(5)

    # Verify compositor is running on DRM
    machine.succeed("pgrep compositor")
    machine.succeed("test -S /run/user/1000/wayland-0")

    # Verify Wayland globals
    output = machine.succeed(
      "su - testuser -c 'XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0 wayland-info'"
    )
    assert "wl_compositor" in output, "wl_compositor not found"
    assert "wl_seat" in output, "wl_seat not found"
    assert "xdg_wm_base" in output, "xdg_wm_base not found"
    assert "wl_shm" in output, "wl_shm not found"
    assert "zwlr_layer_shell_v1" in output, "zwlr_layer_shell_v1 not found"

    # Wait for foot terminal to render
    machine.sleep(3)

    # Verify foot is running and window was mapped
    machine.succeed("pgrep foot")
    machine.log("Compositor and terminal verified!")

    # Take screenshot proving visual output
    machine.screenshot("compositor_screenshot")
    machine.log("Screenshot captured!")

    # A connector plugged into the running session. Each `off` and
    # `on` is the sysfs `status` write, then a synthetic `HOTPLUG=1` uevent
    # (virtio-gpu sends none for the `status` write; the udev rule above turns
    # the written `SYNTH_ARG_HOTPLUG` into the `HOTPLUG` wlroots scans on).
    import json
    import time

    def journal():
        return machine.succeed("journalctl -b --no-pager -o cat")

    def count(text):
        return journal().count(text)

    # The start-up screen cycle (the path before the flag, `sleep` kept).
    machine.wait_until_succeeds("journalctl -b -o cat | grep -q 'screen cycle: on 1 outputs'", timeout=30)
    assert count("screen cycle: off 1 outputs") == 1, "start-up cycle: no off"

    # The idle compositor, foot mapped and the start-up cycle over,
    # 10 s with no input. CPU seconds from /proc/<pid>/stat (utime + stime).
    # The unfixed binary used 1.7 s and committed 24830 frames in the 10 s
    # (a frame event per commit, damage or not); the limit is half of that.
    machine.sleep(2)
    pid = machine.succeed("systemctl show compositor -p MainPID --value").strip()
    tck = int(machine.succeed("getconf CLK_TCK").strip())

    def cpu_seconds():
        fields = machine.succeed(f"cat /proc/{pid}/stat").rsplit(")", 1)[1].split()
        return (int(fields[11]) + int(fields[12])) / tck

    c0 = cpu_seconds()
    t0 = time.monotonic()
    machine.sleep(10)
    idle_cpu = round(cpu_seconds() - c0, 2)
    print(f"idle: {idle_cpu} s CPU in {time.monotonic() - t0:.2f} s")
    assert idle_cpu <= 1.7 / 2, f"idle compositor used {idle_cpu} s CPU in 10 s (limit 0.85 s)"

    # An echo typed into foot after the idle gap still runs and still paints.
    machine.send_chars("echo swc0175 > /tmp/swc0175\n")
    machine.wait_until_succeeds("grep -q swc0175 /tmp/swc0175", timeout=10)
    machine.screenshot("swc0175_after_idle")

    def list_outputs():
        return machine.succeed("su - testuser -c '${pkgs.python3}/bin/python3 ${listOutputs}'")

    def virtual2_at_1280():
        def objs(v):
            if isinstance(v, dict):
                yield v
                for x in v.values():
                    yield from objs(x)
            elif isinstance(v, list):
                for x in v:
                    yield from objs(x)
        return any(o.get("name") == "Virtual-2" and o.get("layoutX") == 1280 and o.get("layoutY") == 0
                   for o in objs(json.loads(list_outputs())))

    status = machine.succeed("ls /sys/class/drm/card*-Virtual-2/status").strip()
    assert "Virtual-2" not in list_outputs(), "Virtual-2 listed before any on"
    uevent = "echo 'change 00000000-0000-0000-0000-000000000000 HOTPLUG=1' > /sys/class/drm/card0/uevent"

    # `on` under a get-status client: no round trip over 250 ms (the unfixed
    # binary's largest was 1079.1 ms), Virtual-2 listed within 3 s.
    machine.succeed("su - testuser -c '${roundTripBg} 4 /tmp/rtts1'")
    machine.sleep(1)
    machine.succeed(f"echo on > {status} && {uevent}")
    t0 = time.monotonic()
    while "Virtual-2" not in list_outputs():
        assert time.monotonic() - t0 < 3, "Virtual-2 not listed within 3 s of on"
        time.sleep(0.1)
    print(f"on: Virtual-2 listed after {time.monotonic() - t0:.2f} s")
    assert virtual2_at_1280(), "Virtual-2 not at 1280,0 after the first on"
    machine.wait_until_succeeds("test -f /tmp/rtts1", timeout=30)
    rtts = [float(x) for x in machine.succeed("cat /tmp/rtts1").split()]
    print(f"on: {len(rtts)} get-status round trips, largest {max(rtts)} ms, next {sorted(rtts)[-5:]}")
    assert len(rtts) > 100, f"too few round trips: {len(rtts)}"
    assert max(rtts) < 250, f"largest get-status round trip {max(rtts)} ms over the on"
    machine.sleep(1)

    # `off`, `on`, `off` inside 1 s; each write is seen by wlroots (its
    # `Received hotplug event` line) before the next goes out.
    triple = """
    set -e
    n() { journalctl -b -o cat | grep -c 'Received hotplug event for' || true; }
    step() {
      before=$(n)
      echo $1 > STATUS
      echo 'change 00000000-0000-0000-0000-000000000000 HOTPLUG=1' > /sys/class/drm/card0/uevent
      i=0
      while [ "$(n)" -le "$before" ]; do i=$((i+1)); [ $i -lt 100 ] || { echo "no hotplug for $1"; exit 1; }; sleep 0.005; done
      echo "$1 seen $(date +%s.%N)"
    }
    start=$(date +%s.%N)
    echo "start $start"
    step off
    step on
    step off
    """.replace("STATUS", status)
    machine.succeed(f"cat > /tmp/triple.sh <<'EOF2'\n{triple}\nEOF2")
    seen_at_before = count("output Virtual-2 at")
    out = machine.succeed("sh /tmp/triple.sh")
    print("triple:", out)
    stamps = [float(l.split()[-1]) for l in out.splitlines() if l.strip()]
    assert stamps[-1] - stamps[0] < 1.0, f"off, on, off took {stamps[-1] - stamps[0]:.3f} s"
    machine.sleep(2)
    assert count("output destroyed during bring-up: Virtual-2") == 1, "the off in the wait did not drop the bring-up"
    assert count("output Virtual-2 at") == seen_at_before, "a bring-up ran after its output was destroyed"
    assert "Virtual-2" not in list_outputs(), "Virtual-2 listed after off, on, off"
    machine.succeed("pgrep compositor")

    # A later `on` brings it up.
    machine.succeed(f"echo on > {status} && {uevent}")
    t0 = time.monotonic()
    while "Virtual-2" not in list_outputs():
        assert time.monotonic() - t0 < 3, "Virtual-2 not listed within 3 s of the later on"
        time.sleep(0.1)
    print("later on: listed;", list_outputs().strip())
    assert virtual2_at_1280(), "Virtual-2 not at 1280,0 after the later on"
    machine.sleep(1)
    machine.screenshot("swc0176_after_second_on")

    # No frame commit of a hotplugged output fails with EBUSY. Earlier runs
    # saw one `Atomic commit failed: Device or resource busy` and one `frame commit
    # FAILED` per bring-up, ~90 ms after `output Virtual-2 at`; counted over the
    # journal after the first `Received hotplug event` line.
    after_hotplug = journal().split("Received hotplug event for", 1)[1]
    busy = after_hotplug.count("Atomic commit failed: Device or resource busy")
    failed = after_hotplug.count("output Virtual-2 frame commit FAILED")
    print(f"{count('output Virtual-2 at')} bring-ups of Virtual-2, busy lines {busy}, frame commit FAILED {failed}")
    assert busy == 0, f"{busy} Atomic commit failed: Device or resource busy after the first hotplug"
    assert failed == 0, f"{failed} output Virtual-2 frame commit FAILED"
    restarts = machine.succeed("systemctl show compositor -p NRestarts").strip()
    assert restarts == "NRestarts=0", restarts

    # The pointer under the shown view, two outputs. A client `far`
    # on Virtual-2, the view shown on Virtual-1 (the focused output).
    def as_user(cmd):
        return machine.succeed(f"su - testuser -c {json.dumps(cmd)}")

    def swc(*args):
        return json.loads(as_user("${swcmsg} " + " ".join(args)))

    def agent():
        return swc("get-status").get("agent")

    def far_count(word):
        return machine.succeed("cat /tmp/far.out").count(word)

    def until(pred, what, timeout=15):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if pred():
                return
            time.sleep(0.25)
        raise AssertionError(f"timed out: {what}")

    machine.wait_until_succeeds("journalctl -b -o cat | grep -q 'agentui.command: spawned pid'", timeout=10)
    until(lambda: agent() == "hidden", f"the stand-in never entered the slot: {swc('get-status')}")

    outs = {}
    def collect(v):
        if isinstance(v, dict):
            if v.get("name") in ("Virtual-1", "Virtual-2"):
                outs[v["name"]] = v
            for x in v.values():
                collect(x)
        elif isinstance(v, list):
            for x in v:
                collect(x)
    collect(json.loads(list_outputs()))
    v1, v2 = outs["Virtual-1"], outs["Virtual-2"]
    lw = max(o["layoutX"] + o["width"] for o in (v1, v2))
    lh = max(o["layoutY"] + o["height"] for o in (v1, v2))

    def ptr(*steps):
        # deco-client's absolute extent is 1920x1080 over the layout box.
        args = []
        for st in steps:
            if isinstance(st, tuple):
                args += ["abs", str(round(st[0] * 1920 / lw)), str(round(st[1] * 1080 / lh))]
            else:
                args.append(st)
        as_user("${decoClientFg} ptr " + " ".join(args))

    # `focus-output` takes the 0-based index into `list-outputs`' order.
    order = [o["name"] for o in swc("list-outputs").get("outputs", [])]
    print(f"output order {order}")
    swc("focus-output", str(order.index("Virtual-2")))
    as_user("${startClient} far window far nobind")
    machine.wait_until_succeeds("grep -q MAPPED /tmp/far.out", timeout=15)
    def far_geometry():
        for w in swc("list-windows").get("windows", []):
            if w.get("title") == "far" and w.get("geometry"):
                return w["geometry"]
        return None
    until(lambda: far_geometry() is not None, "far has no geometry")
    g = far_geometry()
    gx, gy = g["x"], g["y"]
    if gx < v2["layoutX"]:
        gx += v2["layoutX"]
    far_at = (gx + g.get("w", g.get("width")) // 2, gy + g.get("h", g.get("height")) // 2)
    on_v1 = (v1["layoutX"] + v1["width"] // 2, v1["layoutY"] + v1["height"] // 2)
    print(f"layout {lw}x{lh}, far {g} centre {far_at}, Virtual-1 centre {on_v1}")
    assert far_at[0] >= v2["layoutX"], f"far is not on Virtual-2: {far_at}"

    swc("focus-output", str(order.index("Virtual-1")))
    ptr(on_v1)  # the pointer leaves far
    time.sleep(0.5)
    assert swc("agent-toggle").get("type") == "ok"
    until(lambda: agent() == "shown", "agent-toggle did not show the view")

    enters, buttons = far_count("ENTER"), far_count("BUTTON")
    ptr(far_at)
    time.sleep(0.5)
    motion_enters = far_count("ENTER") - enters
    print(f"shown, motion onto far: {motion_enters} ENTER, agent {agent()}")
    assert motion_enters == 0, f"a motion onto far under the shown view entered it ({motion_enters} ENTER)"
    assert agent() == "shown"

    ptr("press", "release")
    time.sleep(0.5)
    print(f"shown, click on far: agent {agent()}, ENTER +{far_count('ENTER') - enters}, BUTTON +{far_count('BUTTON') - buttons}")
    until(lambda: agent() == "hidden", "a click on far did not hide the view")

    # Hidden: a second motion and click reach far.
    ptr(on_v1)
    time.sleep(0.3)
    enters, buttons = far_count("ENTER"), far_count("BUTTON")
    ptr(far_at, "press", "release")
    until(lambda: far_count("ENTER") > enters, "the second motion did not enter far")
    until(lambda: far_count("BUTTON") > buttons, "the second click did not reach far")
    print(f"hidden: ENTER +{far_count('ENTER') - enters}, BUTTON +{far_count('BUTTON') - buttons}")
    machine.succeed("pgrep compositor")
  '';
}
