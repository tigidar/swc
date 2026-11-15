{ pkgs, compositorPackage, strutPackage, swcmsgPackage, ... }:

# VM gate 13, backlog entry strut-pointer-click:
# real wl_pointer hover and clicks on strut's targets. strut-click-test.sh
# covers the same path from the C queue on with synthetic `--click` events;
# this check drives the QEMU PS/2 mouse (strut-pointer-bound-test.nix shape:
# DRM backend, vmport=off) so the events come from libinput.
#
# HMP mouse_move is relative and accelerated, so the cursor is steered by
# feedback: overshoot clamps it to a corner, then small steps follow strut's
# own "[strut] pointer motion x=… y=…" lines until the hover log names the
# target.
#
# Oracle: "[strut] seat: pointer bound"; moving onto the thermal slot logs
# "[strut] hover: thermal repaint X,Y WxH" with W < the panel width; a left
# click there logs "[strut] detail: thermal open, N lines" (N = the guest's
# thermal zones, 1 with none) and swc logs "[layer-shell] new surface:
# strut-detail"; with foot on workspace 1 and swc on workspace 2, a left
# click on the " 1 " cell logs "[strut] click: workspace:1 -> switch-workspace
# 1: ok" and `swcmsg get-status` reports workspace 1.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately. Empty
  # XDG_CONFIG_HOME: strut's defaults (top panel, no autohide).
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    export XDG_CONFIG_HOME=/tmp/strut-empty-config
    mkdir -p "$XDG_CONFIG_HOME"
    setsid ${strutPackage}/bin/strut --log-pointer > /tmp/strut.log 2>&1 < /dev/null &
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-pointer-click-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
      # HMP mouse_move goes to the PS/2 mouse; with vmport on the guest's
      # vmmouse driver takes that device over and drops the packets.
      "-machine" "vmport=off"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      strutPackage
      swcmsgPackage
      pkgs.foot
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
      description = "Scala Compositor (strut pointer click test)";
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
    import re
    import time

    def dump():
        machine.log(machine.succeed("tail -60 /tmp/strut.log; tail -40 /run/user/1000/compositor.log"))

    def last(pattern):
        return machine.succeed(f"grep -E '{pattern}' /tmp/strut.log | tail -1 || true").strip()

    def pos():
        m = re.search(r"x=(-?[0-9.]+) y=(-?[0-9.]+)", last("^\\[strut\\] pointer (enter|motion) "))
        assert m, "no pointer enter/motion line yet"
        return float(m.group(1)), float(m.group(2))

    def hovered():
        m = re.match(r"^\[strut\] hover: (\S+) repaint (-?\d+),(-?\d+) (\d+)x(\d+)$", last("^\\[strut\\] hover: "))
        return (m.group(1), int(m.group(4))) if m else ("none", 0)

    def move(dx, dy):
        machine.send_monitor_command(f"mouse_move {dx} {dy}")
        time.sleep(0.15)

    # Steer y to the bar's middle (the slots are centred on the cross axis).
    def to_mid(h):
        for _ in range(40):
            _, y = pos()
            d = h / 2 - y
            if abs(d) <= 6:
                return
            move(0, int(max(-4, min(4, d))))
        dump()
        raise Exception(f"could not steer the cursor to y={h / 2}, at {pos()}")

    # Step along x by `step` until the hover log names `target`.
    def sweep(target, step):
        for _ in range(800):
            name, w = hovered()
            if name == target:
                return w
            move(step, 0)
        dump()
        raise Exception(f"never hovered {target}; last hover {hovered()}, cursor {pos()}")

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=30)
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    machine.succeed("pgrep compositor")

    # foot on workspace 1, swc on workspace 2: the indicator reads " 1 [2]".
    machine.succeed("su - testuser -c '${swcmsg} spawn ${pkgs.foot}/bin/foot'")
    machine.wait_until_succeeds("su - testuser -c '${swcmsg} list-windows' | grep -q '\"mapped\":true'", timeout=30)
    machine.succeed("su - testuser -c '${swcmsg} switch-workspace 2'")
    machine.succeed("su - testuser -c '${swcmsg} get-status' | grep -q '\"activeWorkspace\":2'")

    zones = int(machine.succeed("find /sys/class/thermal -maxdepth 1 -name 'thermal_zone*' | wc -l").strip())
    want_lines = max(zones, 1)

    # Park the cursor off the bar before strut maps.
    machine.send_monitor_command("mouse_move 0 5000")
    machine.sleep(1)

    machine.succeed("su - testuser -c '${strutBgRunner}'")
    machine.wait_until_succeeds("grep -q '^\\[strut\\] seat: pointer bound$' /tmp/strut.log", timeout=15)
    machine.wait_until_succeeds("grep -q '^\\[strut\\] status: subscribed' /tmp/strut.log", timeout=15)
    panel = last("^\\[strut\\] top panel [0-9]+x[0-9]+")
    m = re.search(r"top panel (\d+)x(\d+)", panel)
    assert m, f"no top panel line: {panel}"
    pw, ph = int(m.group(1)), int(m.group(2))
    machine.sleep(1)
    machine.log(f"strut bound wl_pointer, top panel {pw}x{ph}, {zones} thermal zones")

    # Thermal: clamp to the top-right corner, then walk left.
    machine.send_monitor_command("mouse_move 5000 -5000")
    try:
        machine.wait_until_succeeds("grep -q '^\\[strut\\] pointer enter x=' /tmp/strut.log", timeout=10)
    except Exception:
        dump()
        raise
    to_mid(ph)
    w = sweep("thermal", -4)
    machine.log(f"hover: thermal, repaint width {w} at cursor {pos()}")
    assert 0 < w < pw, f"thermal hover repainted {w} px, panel is {pw} px wide"

    machine.send_monitor_command("mouse_button 1")
    machine.send_monitor_command("mouse_button 0")
    try:
        machine.wait_until_succeeds(f"grep -qF '[strut] detail: thermal open, {want_lines} lines' /tmp/strut.log", timeout=10)
        machine.wait_until_succeeds("grep -qF '[layer-shell] new surface: strut-detail' /run/user/1000/compositor.log", timeout=10)
    except Exception:
        dump()
        raise
    machine.log(f"left click on thermal -> detail open, {want_lines} lines, strut-detail layer surface")

    # Workspace 1: clamp to the top-left corner, then walk right.
    machine.send_monitor_command("mouse_move -5000 0")
    time.sleep(0.3)
    to_mid(ph)
    sweep("workspace:1", 4)
    machine.log(f"hover: workspace:1 at cursor {pos()}")
    machine.send_monitor_command("mouse_button 1")
    machine.send_monitor_command("mouse_button 0")
    try:
        machine.wait_until_succeeds("grep -qF '[strut] click: workspace:1 -> switch-workspace 1: ok' /tmp/strut.log", timeout=10)
        machine.wait_until_succeeds("su - testuser -c '${swcmsg} get-status' | grep -q '\"activeWorkspace\":1'", timeout=10)
    except Exception:
        dump()
        raise
    machine.log(machine.succeed("grep -E '^\\[strut\\] (hover|click|detail): ' /tmp/strut.log"))

    machine.succeed("pgrep -x strut")
    machine.succeed("pgrep compositor")
    machine.log("real wl_pointer: thermal hover + click -> detail popup, workspace:1 click -> swc on workspace 1")
  '';
}
