{ pkgs, compositorPackage, strutPackage, ... }:

# VM gate 4: strut gets a wl_pointer
# and the pointer reaches its layer-shell surface. checks/strut-seat-test.sh
# asserts the headless negative only (no input device → seat caps 0, no
# pointer). Here the DRM backend (keyboard-test.nix shape) sees the QEMU
# usb-tablet that qemu-vm.nix attaches on x86 and the PS/2 mouse, so swc advertises
# WL_SEAT_CAPABILITY_POINTER; pointerOnSurface sends wl_pointer.enter
# when the cursor lands on the bar.
#
# Oracle: the packaged strut under `--log-pointer` logs
# "[strut] seat: pointer bound"; after a `mouse_move` onto the top bar it logs
# "[strut] pointer enter x=" (none before the move); strut and the compositor
# are alive afterwards.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately.
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    setsid strut --log-pointer > /tmp/strut.log 2>&1 < /dev/null &
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-pointer-bound-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
      # HMP mouse_move sends relative motion, which QEMU hands to the PS/2
      # mouse. With vmport on, the guest's vmmouse driver takes over the PS/2
      # device and drops those packets (libinput saw no POINTER_MOTION at all).
      "-machine" "vmport=off"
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
      description = "Scala Compositor (strut pointer test)";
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

    # HMP mouse_move is relative (QEMU routes it to the PS/2 mouse, not the
    # absolute usb-tablet), so park the cursor by overshooting: wlr_cursor
    # clamps it to the bottom edge, well below the 32 px bar.
    machine.send_monitor_command("mouse_move 0 5000")
    machine.sleep(1)

    machine.succeed("su - testuser -c '${strutBgRunner}'")
    machine.wait_until_succeeds("grep -q '^\\[strut\\] seat: pointer bound$' /tmp/strut.log", timeout=15)
    machine.wait_until_succeeds("grep -q '^\\[strut\\] .*panel ' /tmp/strut.log", timeout=15)
    machine.sleep(1)
    n0 = int(machine.succeed("grep -c '^\\[strut\\] pointer enter x=' /tmp/strut.log || true").strip())
    assert n0 == 0, f"expected no pointer enter before the move, saw {n0}"
    machine.log("strut bound wl_pointer, cursor off the bar")

    # Overshoot upwards: the cursor clamps to y=0, inside the top bar.
    machine.send_monitor_command("mouse_move 0 -5000")
    try:
        machine.wait_until_succeeds("grep -q '^\\[strut\\] pointer enter x=' /tmp/strut.log", timeout=10)
    except Exception:
        machine.log(machine.succeed("cat /tmp/strut.log; tail -40 /run/user/1000/compositor.log"))
        raise
    machine.log(machine.succeed("grep '^\\[strut\\] pointer ' /tmp/strut.log | head -3"))

    machine.succeed("pgrep -x strut")
    machine.succeed("pgrep compositor")
    machine.log("mouse_move onto the bar -> '[strut] pointer enter', strut and compositor alive")
  '';
}
