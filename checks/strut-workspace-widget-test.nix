{ pkgs, compositorPackage, strutPackage, swcmsgPackage, ... }:

# Backlog entry strut-workspace-widget: the
# Nix-packaged strut finds the session's runtime-dir IPC socket and its
# workspace widget follows swc's `subscribe` feed.
#
# Oracle: strut logs "[strut] status: subscribed to /run/user/1000/swc-ro.sock"
# (the read-only tier socket);
# a `grim -o HEADLESS-1` shot then has > 0 px of Workspaces.ActiveFg
# (f9 e2 af) for "[1]", and after `swcmsg switch-workspace 3` a different,
# still > 0 count ("[3]"). `strut --no-status` draws 0 such px and never
# subscribes. checks/strut-status-test.sh covers the devShell build; this
# check covers the packaged binaries in a booted session.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=1
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately.
  # $1 = log file, remaining args go to strut. Empty XDG_CONFIG_HOME:
  # strut's defaults (top panel, default colours).
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    export XDG_CONFIG_HOME=/tmp/strut-empty-config
    mkdir -p "$XDG_CONFIG_HOME"
    log="$1"; shift
    setsid ${strutPackage}/bin/strut "$@" > "$log" 2>&1 < /dev/null &
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

  # Prints the number of f9 e2 af (Workspaces.ActiveFg) pixels on HEADLESS-1.
  activePx = pkgs.writeShellScript "active-px" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.grim pkgs.coreutils pkgs.gnugrep ]}
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    shot=$(mktemp --suffix=.ppm)
    grim -t ppm -o HEADLESS-1 "$shot"
    header=$(head -n 3 "$shot" | wc -c)
    tail -c +"$((header + 1))" "$shot" | od -An -v -tx1 -w3 | grep -c '^ f9 e2 af$' || true
    rm -f "$shot"
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-workspace-widget-test";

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
      swcmsgPackage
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
      description = "Scala Compositor (strut workspace widget test)";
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
    import time

    def active_px():
      return int(machine.succeed("su - testuser -c '${activePx}'").strip())

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=30)
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    machine.succeed("pgrep compositor")

    before = active_px()
    machine.log(f"before strut: active-colour px {before}")
    assert before == 0, f"active-workspace colour on screen before strut: {before} px"

    # --no-status: no subscription, no indicator.
    machine.succeed("su - testuser -c '${strutBgRunner} /tmp/strut-nostatus.log --no-status'")
    machine.wait_until_succeeds("grep -qF '[strut] top panel 1920x32' /tmp/strut-nostatus.log", timeout=15)
    machine.sleep(1)
    nostatus = active_px()
    machine.log(f"--no-status: active-colour px {nostatus}")
    machine.fail("grep -qF 'status: subscribed' /tmp/strut-nostatus.log")
    assert nostatus == 0, f"--no-status drew {nostatus} active-colour px"
    machine.succeed("pkill -x strut")
    machine.wait_until_fails("pgrep -x strut", timeout=10)

    machine.succeed("su - testuser -c '${strutBgRunner} /tmp/strut.log'")
    machine.wait_until_succeeds(
      "grep -qF '[strut] status: subscribed to /run/user/1000/swc-ro.sock' /tmp/strut.log", timeout=15)

    ws1 = 0
    for _ in range(20):
      ws1 = active_px()
      if ws1 > 0:
        break
      time.sleep(0.25)
    machine.log(f"workspace 1: active-colour px {ws1}")
    assert ws1 > 0, "no active-workspace (f9 e2 af) pixel with strut subscribed"

    machine.succeed("su - testuser -c '${swcmsg} switch-workspace 3'")
    ws3 = ws1
    for _ in range(20):
      time.sleep(0.25)
      ws3 = active_px()
      if ws3 > 0 and ws3 != ws1:
        break
    machine.log(f"workspace 3: active-colour px {ws3}")
    assert ws3 > 0 and ws3 != ws1, f"indicator did not change after switch-workspace 3 ({ws1} -> {ws3} px)"

    machine.succeed("pgrep -x strut")
    machine.succeed("pgrep compositor")
    machine.log(f"strut workspace widget: subscribed, [1] {ws1} px, [3] {ws3} px, 0 before strut and with --no-status")
  '';
}
