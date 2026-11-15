{ pkgs, compositorPackage, strutPackage, ... }:

# VM gate 12: auto-hide reveals on a real
# wl_pointer enter, hides again after grace_ms once the pointer leaves, and
# SIGUSR1 toggles from Hidden regardless of hover. strut-loop-test.sh covers
# the SIGUSR1 toggle's resize round trip headlessly; hover needs the QEMU
# pointer (strut-pointer-bound-test.nix shape: DRM backend, vmport=off).
#
# Oracle: with config.json `{"autohide":true,"strip_px":2,"grace_ms":300}`
# strut logs "[strut] top panel <W>x2, exclusive zone 0"; a mouse_move onto
# the strip logs "[strut] visibility: Hidden -> Revealed(Hover)" (and no
# "-> Hidden" while the cursor stays on the bar); moving off logs
# "[strut] visibility: Revealed(Hover) -> Hidden"; `pkill -USR1 -x strut`
# with the cursor off the bar logs "[strut] visibility: Hidden ->
# Revealed(Toggle)". No "[strut] autohide:" failure line; strut and the
# compositor are alive afterwards.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  configHome = pkgs.writeTextDir "strut/config.json" ''
    {"autohide":true,"strip_px":2,"grace_ms":300}
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately.
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    export XDG_CONFIG_HOME=${configHome}
    setsid strut --log-pointer > /tmp/strut.log 2>&1 < /dev/null &
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-autohide-reveal-test";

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
      description = "Scala Compositor (strut autohide test)";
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
    def strut_log():
        return machine.succeed("cat /tmp/strut.log; tail -40 /run/user/1000/compositor.log")

    def count(pattern):
        return int(machine.succeed(f"grep -c '{pattern}' /tmp/strut.log || true").strip())

    machine.wait_for_unit("multi-user.target")
    machine.sleep(5)

    machine.succeed("pgrep compositor")
    machine.succeed("test -S /run/user/1000/wayland-0")

    # Park the cursor off the bar (HMP mouse_move is relative; wlr_cursor
    # clamps the overshoot to the bottom edge).
    machine.send_monitor_command("mouse_move 0 5000")
    machine.sleep(1)

    machine.succeed("su - testuser -c '${strutBgRunner}'")
    machine.wait_until_succeeds("grep -q '^\\[strut\\] seat: pointer bound$' /tmp/strut.log", timeout=15)
    try:
        machine.wait_until_succeeds("grep -Eq '^\\[strut\\] top panel [0-9]+x2, exclusive zone 0$' /tmp/strut.log", timeout=15)
    except Exception:
        machine.log(strut_log())
        raise
    machine.sleep(1)
    n0 = count("^\\[strut\\] visibility: ")
    assert n0 == 0, f"expected no visibility change before the move, saw {n0}"
    machine.log("strut docked at the 2 px sentinel strip, Hidden")

    # Overshoot upwards: the cursor clamps to y=0, inside the 2 px strip.
    machine.send_monitor_command("mouse_move 0 -5000")
    try:
        machine.wait_until_succeeds("grep -q '^\\[strut\\] visibility: Hidden -> Revealed(Hover)$' /tmp/strut.log", timeout=10)
    except Exception:
        machine.log(strut_log())
        raise
    # Still on the (now full-thickness) bar, well past grace_ms: stays revealed.
    machine.sleep(2)
    n1 = count("^\\[strut\\] visibility: Revealed(Hover) -> Hidden$")
    assert n1 == 0, f"panel hid while the pointer was on it ({n1})"
    machine.log("hover on the strip -> Revealed(Hover), held past grace_ms")

    machine.send_monitor_command("mouse_move 0 5000")
    try:
        machine.wait_until_succeeds("grep -q '^\\[strut\\] visibility: Revealed(Hover) -> Hidden$' /tmp/strut.log", timeout=10)
    except Exception:
        machine.log(strut_log())
        raise
    machine.log("pointer off the bar -> Hidden after grace_ms")

    machine.succeed("pkill -USR1 -x strut")
    try:
        machine.wait_until_succeeds("grep -q '^\\[strut\\] visibility: Hidden -> Revealed(Toggle)$' /tmp/strut.log", timeout=10)
    except Exception:
        machine.log(strut_log())
        raise
    machine.log(machine.succeed("grep '^\\[strut\\] visibility: ' /tmp/strut.log"))

    nf = count("^\\[strut\\] autohide: ")
    assert nf == 0, f"autohide resize/realloc failure lines: {nf}"
    machine.succeed("pgrep -x strut")
    machine.succeed("pgrep compositor")
    machine.log("strip -> hover reveal -> grace hide -> SIGUSR1 toggle; strut and compositor alive")
  '';
}
