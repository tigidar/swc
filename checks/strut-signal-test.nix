{ pkgs, compositorPackage, strutPackage, ... }:

# VM gate 1: the *packaged* strut answers the
# operator's signal form. strut-loop-test.sh proves the poll loop's self-pipe
# on the dev build run through a `strut` symlink; this check proves the Nix
# package installs a binary whose comm is `strut`, so `pkill -USR1 -x strut`
# (the form the Super+B chord sends) reaches it inside a booted system.
#
# Oracle: strut started with `--log-loop` logs ">= 2 '[strut] tick'" lines;
# `pkill -USR1 -x strut` (as testuser) exits 0 and strut logs exactly one
# "[strut] signal: toggle"; `pkill -USR2 -x strut` exits 0 and strut logs
# exactly one "[strut] signal: reload"; strut is alive after both.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=1
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately. Runs the
  # binary by its installed name off PATH, the way an autostart line would.
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    setsid strut --log-loop > /tmp/strut.log 2>&1 < /dev/null &
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-signal-test";

  nodes.machine = { pkgs, ... }: {
    # Headless backend (SWC_HEADLESS_OUTPUTS=1) — no GPU needed.
    virtualisation.qemu.options = [
      "-vga" "none"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      strutPackage
    ];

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
      description = "Scala Compositor (strut signal test)";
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
    machine.sleep(2)
    ticks = int(machine.succeed("grep -c '^\\[strut\\] tick ' /tmp/strut.log").strip())
    assert ticks >= 2, f"expected >= 2 '[strut] tick' lines, saw {ticks}"
    machine.log(f"strut is up under its packaged name: {ticks} ticks")

    for sig, word in (("USR1", "toggle"), ("USR2", "reload")):
      machine.succeed(f"su - testuser -c 'pkill -{sig} -x strut'")
      machine.wait_until_succeeds(f"grep -q '^\\[strut\\] signal: {word}$' /tmp/strut.log", timeout=5)
      n = int(machine.succeed(f"grep -c '^\\[strut\\] signal: {word}$' /tmp/strut.log").strip())
      assert n == 1, f"SIG{sig}: expected exactly one '[strut] signal: {word}' line, saw {n}"
      machine.succeed("pgrep -x strut")
      machine.log(f"pkill -{sig} -x strut -> '[strut] signal: {word}', strut still alive")

    machine.succeed("pgrep compositor")
    machine.log("strut signal check passed!")
  '';
}
