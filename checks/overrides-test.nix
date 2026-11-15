{ pkgs, compositorPackage, swcmsgPackage, ... }:

# The per-user overrides.json over /etc/swc/config.json, full
# compositor in a VM. HOME comes from systemd's User=, so the overrides file
# is found at the default $HOME/.config/swc/overrides.json (no
# $SWC_OVERRIDES). Checks: a pointer.naturalScroll override applies at boot;
# an ipcSockets entry in it is refused and swc.sock keeps its privileged
# grant (spawn over the real socket still works); reload-config re-reads
# both files and names the file at fault on invalid JSON and on a
# group-writable file; a strut section is silent.

let
  overridesPath = "/home/testuser/.config/swc/overrides.json";

  systemConfig = pkgs.writeText "swc-config.json" (builtins.toJSON {
    pointer = { naturalScroll = false; };
    touchpad = { naturalScroll = true; };
    screenCycleOffSeconds = 3;
  });

  bootOverrides = pkgs.writeText "overrides-boot.json" (builtins.toJSON {
    pointer = { naturalScroll = true; };
    ipcSockets = { "swc.sock" = "observe"; };
  });

  reloadOverrides = pkgs.writeText "overrides-reload.json" (builtins.toJSON {
    screenCycleOffSeconds = 9;
    strut = { autohide = true; };
  });

  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export COMPOSITOR_AUTOSTART=1
    export COMPOSITOR_TERM="${pkgs.foot}/bin/foot"
    exec ${compositorPackage}/bin/compositor
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';
in
pkgs.testers.runNixOSTest {
  name = "overrides-test";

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
    ];

    environment.etc."swc/config.json".source = systemConfig;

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

    # Not wanted by any target: the test script writes overrides.json first.
    systemd.services.compositor = {
      description = "Scala Compositor";
      after = [ "systemd-user-sessions.service" ];
      conflicts = [ "getty@tty1.service" ];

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
        # PAMName moves the process into a logind session scope, so the log
        # is queried by identifier, not by unit.
        SyslogIdentifier = "compositor";
      };
    };
  };

  testScript = ''
    import json

    OV = "${overridesPath}"
    SYS = "/etc/swc/config.json"

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    def put(src, mode="0644"):
        machine.succeed(f"install -D -m {mode} -o testuser -g users {src} {OV}")

    def reload_and_wait(needle):
        machine.succeed("su - testuser -c '${swcmsg} reload-config'")
        machine.wait_until_succeeds(f"journalctl -t compositor --no-pager -o cat | grep -F {json.dumps(needle)}", timeout=10)

    def reload_rejected_and_wait(needle):
        # A rejected file is `err`, swcmsg rc 1.
        out = machine.fail("su - testuser -c '${swcmsg} reload-config'")
        assert "running configuration kept" in out, out
        machine.wait_until_succeeds(f"journalctl -t compositor --no-pager -o cat | grep -F {json.dumps(needle)}", timeout=10)

    machine.wait_for_unit("multi-user.target")
    put("${bootOverrides}")
    machine.succeed("systemctl start compositor")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    machine.wait_until_succeeds("journalctl -t compositor --no-pager -o cat | grep -F 'natural scroll'", timeout=30)

    # ── boot: overrides.json changes pointer.naturalScroll ─────────────
    out = swc_log()
    assert f"config: {SYS} + {OV}: 0 output entries" in out, out
    assert "natural scroll mouse on, touchpad on" in out, out

    # ── boot: ipcSockets in overrides.json is refused, grants unchanged ─
    assert f"config: {OV}: ipcSockets is read from /etc/swc/config.json only; ignored" in out, out
    assert "listening on /run/user/1000/swc.sock tier=privileged" in out, out
    # A privileged-only command over the real socket still works: the
    # override's "observe" never reached the grants.
    machine.wait_until_succeeds("pgrep foot", timeout=30)
    r = machine.succeed("su - testuser -c '${swcmsg} spawn ${pkgs.foot}/bin/foot'")
    assert '"type":"ok"' in r, r
    machine.wait_until_succeeds(
        "su - testuser -c '${swcmsg} list-windows' | grep -o '\"mapped\":true' | wc -l | grep -qx 2", timeout=30)

    # ── reload: both files re-read; strut's section is silent ──────────
    put("${reloadOverrides}")
    reload_and_wait(f"reload-config: {SYS} + {OV}: 0 output entries (), start-up screen cycle off, off 9 s")
    assert not [l for l in swc_log().splitlines() if "strut" in l], swc_log()

    # ── reload: invalid JSON in overrides keeps the running config ─────
    machine.succeed(f"su - testuser -c 'printf %s \"{{oops\" > {OV}'")
    reload_rejected_and_wait(f"reload-config: {OV}: config: {OV}: invalid JSON")
    bad = [l for l in swc_log().splitlines() if "invalid JSON" in l]
    assert bad and bad[-1].endswith("; ignored; running configuration kept"), bad

    # ── reload: a group-writable overrides.json is ignored ─────────────
    put("${reloadOverrides}", mode="0664")
    reload_rejected_and_wait(f"{OV} is writable by group or others (mode 0664); ignored; running configuration kept")

    # A good file again: applied.
    put("${reloadOverrides}")
    machine.succeed("su - testuser -c '${swcmsg} reload-config'")
    machine.wait_until_succeeds(
        f"journalctl -t compositor --no-pager -o cat | grep -cF 'reload-config: {SYS} + {OV}: 0 output entries' | grep -qx 2", timeout=10)
    machine.succeed("pgrep compositor")

    # ── reload: a FIFO at overrides.json is refused as not a regular file ─
    # A FIFO passes the ownership trust check (testuser owns it,
    # mode 0600), so without the type check `reload-config` would open it
    # for read and block the event loop waiting for a writer that never
    # comes. `timeout 10` bounds the check itself: a regression here hangs
    # instead of failing fast.
    # As root: the overrides directory `install -D` made is root-owned, so
    # testuser cannot rm/mkfifo inside it. chown the FIFO to testuser after
    # (its uid is what the trust check reads).
    machine.succeed(f"rm -f {OV} && mkfifo -m 0600 {OV} && chown testuser:users {OV}")
    rc, out = machine.execute("timeout 10 su - testuser -c '${swcmsg} reload-config'")
    machine.log(f"FIFO reload-config rc {rc}: {out}")
    assert rc == 1, (rc, out)
    assert "not a regular file" in out, out

    # The event loop is still running: list-outputs answers right away.
    machine.succeed("su - testuser -c '${swcmsg} list-outputs'")

    rc, out = machine.execute("timeout 10 su - testuser -c '${swcmsg} check-config'")
    machine.log(f"FIFO check-config rc {rc}: {out}")
    assert rc == 1, (rc, out)
    assert "not a regular file" in out, out

    # Remove the FIFO and write a valid file again: reload-config recovers.
    machine.succeed(f"rm -f {OV}")
    put("${reloadOverrides}")
    rc, out = machine.execute("su - testuser -c '${swcmsg} reload-config'")
    assert rc == 0, (rc, out)
    machine.succeed("pgrep compositor")
  '';
}
