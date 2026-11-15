{ pkgs, compositorPackage, strutPackage, ... }:

# VM gate 2: the *packaged* strut reads its own
# config file. strut-config-test.sh proves the file → CLI precedence on the
# dev build; this check proves the Nix package resolves
# $XDG_CONFIG_HOME/strut/config.json when started by its installed name inside
# a booted system.
#
# Oracle: strut started with `XDG_CONFIG_HOME=<dir>` and no CLI flags, where
# `<dir>/strut/config.json` is `{"edge":"bottom","thickness":24}`, logs
# "[strut] bottom panel 1920x24" (headless output 1920x1080); exactly one
# "[strut] config:" warning — the legacy-file deprecation line,
# since this fixture has no `overrides.json` `strut` section — and no other
# text; strut is alive afterwards. (The legacy
# path prints that one line by design; a zero-warning oracle predates it.)

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=1
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  configHome = pkgs.writeTextDir "strut/config.json" ''
    {"edge":"bottom","thickness":24}
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately. Runs the
  # binary by its installed name off PATH, no flags, the way an autostart
  # line would; the edge and thickness come only from the config file.
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    export XDG_CONFIG_HOME=${configHome}
    setsid strut > /tmp/strut.log 2>&1 < /dev/null &
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-config-packaged-test";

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
      description = "Scala Compositor (strut config test)";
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
    machine.wait_until_succeeds("grep -q '^\\[strut\\] bottom panel 1920x24,' /tmp/strut.log", timeout=15)
    machine.log(machine.succeed("grep '^\\[strut\\] bottom panel' /tmp/strut.log").strip())

    warnings = int(machine.succeed("grep -c '^\\[strut\\] config:' /tmp/strut.log || true").strip())
    assert warnings == 1, f"expected exactly one '[strut] config:' warning (legacy-file deprecation), saw {warnings}"
    warning_line = machine.succeed("grep '^\\[strut\\] config:' /tmp/strut.log").strip()
    assert "is deprecated" in warning_line, f"expected the deprecation line, saw: {warning_line}"

    machine.succeed("pgrep -x strut")
    machine.succeed("pgrep compositor")
    machine.log("strut config check passed!")
  '';
}
