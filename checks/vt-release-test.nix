{ pkgs, compositorPackage, swcmsgPackage, ... }:

# swc must release the VT on every exit path. The session controller
# (wlr_session_destroy -> libseat_close_seat -> logind ReleaseControl) is the
# only route to logind's vt_restore(), which issues VT_SETMODE {VT_AUTO}. If it
# never runs, tty1 stays in VT_PROCESS with logind as vt_pid, logind refuses to
# ack the next switch, and `chvt 2` blocks forever (the 2026-07-31 laptop
# lockout). Two exit paths, each from a fresh service start:
#   1. `swcmsg exit`             -> shutdown() on the main loop
#   2. `systemctl stop`          -> SIGTERM -> self-pipe -> shutdown()
# TTYVHangup is deliberately absent: the production module dropped it (fix E),
# and with it systemd hangs up logind's own vtfd, an independent route into the
# same deadlock.
let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export COMPOSITOR_AUTOSTART=1
    export COMPOSITOR_TERM="${pkgs.foot}/bin/foot"
    exec ${compositorPackage}/bin/compositor 2>>/run/user/1000/compositor.log
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';
in
pkgs.testers.runNixOSTest {
  name = "vt-release-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [ "-vga" "none" "-device" "virtio-gpu-pci" ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [ compositorPackage swcmsgPackage pkgs.foot pkgs.kbd ];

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
      description = "Scala Compositor (VT release test)";
      after = [ "systemd-user-sessions.service" ];
      conflicts = [ "getty@tty1.service" ];
      wantedBy = [ "graphical.target" ];

      serviceConfig = {
        ExecStart = compositorLauncher;
        User = "testuser";
        TTYPath = "/dev/tty1";
        TTYReset = "yes";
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
    def wait_up():
      machine.wait_for_unit("compositor.service")
      machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=60)
      machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=60)
      machine.succeed("test \"$(cat /sys/class/tty/tty0/active)\" = tty1")

    def assert_vt_released(case):
      machine.wait_until_fails("systemctl is-active --quiet compositor.service", timeout=30)
      # A VT_PROCESS VT left behind by an unreleased session makes chvt block
      # in VT_WAITACTIVE forever; the timeout turns that into a failure.
      machine.succeed("timeout 10 chvt 2")
      active = machine.succeed("cat /sys/class/tty/tty0/active").strip()
      assert active == "tty2", f"{case}: VT not released, active={active}"
      machine.succeed("timeout 10 chvt 1")
      logind = machine.succeed("journalctl -u systemd-logind --no-pager")
      assert "Failed to restore VT" not in logind, f"{case}: logind failed to restore VT:\n{logind}"
      machine.log(f"{case}: VT released (tty2 active after chvt 2)")

    machine.wait_for_unit("multi-user.target")

    # ── Case 1: swcmsg exit ─────────────────────────────────────────
    wait_up()
    machine.succeed("su - testuser -c '${swcmsg} exit'")
    assert_vt_released("swcmsg exit")

    # ── Case 2: systemctl stop (SIGTERM) ────────────────────────────
    machine.succeed("systemctl start compositor.service")
    wait_up()
    machine.succeed("systemctl stop compositor.service")
    assert_vt_released("systemctl stop")
    comp_log = machine.succeed("cat /run/user/1000/compositor.log")
    assert "signal 15" in comp_log, f"SIGTERM path did not run teardown:\n{comp_log}"

    machine.log("vt-release-test: both exit paths release the VT")
  '';
}
