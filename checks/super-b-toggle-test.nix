{ pkgs, compositorPackage, strutPackage, ... }:

# VM gate 3: the Super+B chord reaches strut.
# TogglePanelSpec proves KeyBindingMap.default maps Super+B to TogglePanel and
# KeyActionHandler spawns `pkill -USR1 -x strut`; strut-signal-test proves the
# packaged strut answers that pkill. This check joins the two through a real
# keyboard: a QEMU key press on the DRM backend (keyboard-test.nix shape — the
# headless backend has no input devices) goes through libinput, the
# compositor's binding table and execvp of `pkill` off the compositor's PATH.
#
# Oracle: with the packaged strut running under `--log-loop`, one
# `send_key("meta_l-b")` makes strut log exactly one "[strut] signal: toggle";
# strut and the compositor are alive afterwards.
#
# The launcher's $PATH scan off the event loop: the same machine,
# because this is the cheap check with `send_key` on the DRM backend. The
# compositor's PATH starts with a directory of 20 000 executables, then a
# directory with one executable that appends to a marker file. A Python client
# runs `get-status` in a loop while Super+Space opens the launcher: the largest
# round trip is under 250 ms. The typed name and Return run the executable. Each
# later open gives the same name count, a hide stops the scan, and a typed prefix
# with Return proves the last directory reached the candidates (`sh -c` of a
# prefix runs nothing).
#
# The submit waits for the scan: `PATH` also has a one-entry
# directory, `swc0160-first` (`xqzx`), before the 20 000-file directory, and a
# second executable, `qz`, alongside `zzscanlast` in the last directory. "qz"
# is a substring of "xqzx" (tier 2) but an exact match of "qz" itself
# (tier 0). A burst — open, type "qz", Return, no sleep between them — lands
# inside the scan of the 20 000-file directory (≥ 312 ms at 64 entries/ms),
# well before the last directory is reached: on the unfixed logic `ret` acts
# on "xqzx", the best match so far; on the fixed logic the submit waits for
# the complete delivery and runs "qz", the true best match.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    # The chord spawns `pkill` by name; a login session has procps on PATH,
    # a bare systemd service does not.
    # All scan directories are made by `scanFixture`, after start.
    export PATH=/tmp/swc0160-first:/tmp/swc0156-many:/tmp/swc0156-last:${pkgs.procps}/bin:$PATH
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately. Runs the
  # binary by its installed name off PATH, so its comm is `strut`.
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    setsid strut --log-loop > /tmp/strut.log 2>&1 < /dev/null &
  '';

  # 20 000 executables, then one that appends to the marker file.
  # A one-entry directory ahead of the 20 000 (marker A), and a
  # second executable in the last directory (marker B).
  scanFixture = pkgs.writeShellScript "scan-fixture" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils pkgs.findutils ]}
    mkdir -p /tmp/swc0160-first /tmp/swc0156-many /tmp/swc0156-last
    cd /tmp/swc0156-many
    seq -f 'swc0156f%05g' 1 20000 | xargs touch
    find . -type f -exec chmod +x {} +
    printf '#!/bin/sh\necho run >> /tmp/swc0156.marker\n' > /tmp/swc0156-last/zzscanlast
    chmod +x /tmp/swc0156-last/zzscanlast
    printf '#!/bin/sh\necho run >> /tmp/swc0160-a.marker\n' > /tmp/swc0160-first/xqzx
    chmod +x /tmp/swc0160-first/xqzx
    printf '#!/bin/sh\necho run >> /tmp/swc0160-b.marker\n' > /tmp/swc0156-last/qz
    chmod +x /tmp/swc0156-last/qz
  '';

  # One `get-status` per connection for argv[1] seconds; the round
  # trips in ms, one per line, land in argv[2] by a rename when the loop ends.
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
in
pkgs.testers.runNixOSTest {
  name = "super-b-toggle-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      strutPackage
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
      description = "Scala Compositor (Super+B toggle test)";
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

    machine.succeed("pgrep compositor")
    machine.succeed("test -S /run/user/1000/wayland-0")

    machine.succeed("su - testuser -c '${strutBgRunner}'")
    machine.wait_until_succeeds("grep -q '^\\[strut\\] tick ' /tmp/strut.log", timeout=15)
    n0 = int(machine.succeed("grep -c '^\\[strut\\] signal: toggle$' /tmp/strut.log || true").strip())
    assert n0 == 0, f"expected no toggle before the chord, saw {n0}"
    machine.log("strut is up under its packaged name, no toggle yet")

    machine.send_key("meta_l-b")
    machine.wait_until_succeeds("grep -q '^\\[strut\\] signal: toggle$' /tmp/strut.log", timeout=10)
    machine.sleep(1)
    n = int(machine.succeed("grep -c '^\\[strut\\] signal: toggle$' /tmp/strut.log").strip())
    assert n == 1, f"Super+B: expected exactly one '[strut] signal: toggle' line, saw {n}"

    machine.succeed("pgrep -x strut")
    machine.succeed("pgrep compositor")
    machine.log("Super+B -> '[strut] signal: toggle', strut and compositor alive")

    machine.succeed("su - testuser -c '${scanFixture}'")

    def scans():
        out = machine.succeed("grep '^\\[launcher\\] path scan: ' /run/user/1000/compositor.log || true")
        return [int(line.split()[3]) for line in out.splitlines()]

    def markers():
        return int(machine.succeed("cat /tmp/swc0156.marker 2>/dev/null | wc -l").strip())

    machine.succeed("su - testuser -c '${roundTripBg} 6 /tmp/rtts1'")
    machine.sleep(1)
    machine.send_key("meta_l-spc")
    machine.wait_until_succeeds("test -f /tmp/rtts1", timeout=30)
    rtts = [float(x) for x in machine.succeed("cat /tmp/rtts1").split()]
    print(f"open 1: {len(rtts)} get-status round trips, largest {max(rtts)} ms: {sorted(rtts)[-20:]}")
    assert max(rtts) < 250, rtts
    # The window held the whole scan: the line is there when the client ends.
    first = scans()
    assert len(first) == 1, first
    assert first[0] >= 20001, first
    names = first[0]

    machine.send_chars("zzscanlast")
    machine.send_key("ret")
    machine.wait_until_succeeds("test -s /tmp/swc0156.marker", timeout=10)
    assert markers() == 1

    # Open 2: complete, then Escape.
    machine.send_key("meta_l-spc")
    machine.wait_until_succeeds("test $(grep -c '^\\[launcher\\] path scan: ' /run/user/1000/compositor.log) -eq 2", timeout=30)
    assert scans() == [names, names], scans()
    machine.send_key("esc")

    # An Escape inside the scan stops it: no completion line after it.
    machine.send_key("meta_l-spc")
    machine.send_key("esc")
    machine.sleep(5)
    assert scans() == [names, names], scans()

    # Open, Escape and open at once: one complete scan, not two.
    machine.send_key("meta_l-spc")
    machine.send_key("esc")
    machine.send_key("meta_l-spc")
    machine.wait_until_succeeds("test $(grep -c '^\\[launcher\\] path scan: ' /run/user/1000/compositor.log) -eq 3", timeout=30)
    machine.sleep(3)
    assert scans() == [names, names, names], scans()

    # A prefix reaches the executable only through the candidates.
    machine.send_chars("zzscanl")
    machine.send_key("ret")
    machine.wait_until_succeeds("test $(wc -l < /tmp/swc0156.marker) -eq 2", timeout=10)
    assert markers() == 2

    # A burst landing mid-scan waits for the complete delivery.
    # Open, then immediately type "qz" and Return with no sleep between
    # them: this lands inside the 20 000-file directory's scan (>= 312 ms
    # at 64 entries/ms), well before "qz" itself (the last directory) is
    # reached. On the unfixed logic `ret` acts on "xqzx" — a substring
    # match (tier 2), the best match so far — and writes marker A. On the
    # fixed logic the submit waits for the complete delivery, which runs
    # "qz" — an exact match (tier 0), the true best match — and writes
    # marker B.
    machine.send_key("meta_l-spc")
    machine.send_chars("qz")
    machine.send_key("ret")
    machine.wait_until_succeeds(
        "test -s /tmp/swc0160-a.marker -o -s /tmp/swc0160-b.marker", timeout=20
    )
    scanLine = machine.succeed(
        "grep '^\\[launcher\\] path scan: ' /run/user/1000/compositor.log | tail -1"
    ).strip()
    machine.log(f"last scan line after the burst: {scanLine}")
    aCount = int(machine.succeed("test -f /tmp/swc0160-a.marker && wc -l < /tmp/swc0160-a.marker || echo 0").strip())
    bCount = int(machine.succeed("test -f /tmp/swc0160-b.marker && wc -l < /tmp/swc0160-b.marker || echo 0").strip())
    machine.log(f"marker A (xqzx) = {aCount}, marker B (qz) = {bCount}")
    assert bCount == 1, (aCount, bCount)
    assert aCount == 0, (aCount, bCount)

    machine.succeed("pgrep compositor")
    assert machine.succeed("systemctl show -p NRestarts --value compositor").strip() == "0"
    machine.log("path scan in steps, complete on each open, stopped by a hide")
    machine.log("a submit mid-scan waits for the complete delivery, not the best match so far")
  '';
}
