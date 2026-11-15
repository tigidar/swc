{ pkgs, compositorPackage, swcmsgPackage, ... }:

# `cursor.theme` and `cursor.size` of the config file reach the
# compositor's xcursor manager at start-up and on `reload-config`, and the
# compositor exports the applied values as `XCURSOR_THEME` / `XCURSOR_SIZE`
# to what it spawns. The `keyboard-config-test` launch model (systemd
# service, TTY/PAM, `SyslogIdentifier` + `journalctl -t`). A service has no
# session env, so the launcher sets `XCURSOR_PATH` the way a NixOS session
# does and no `XCURSOR_*`: the file is the only source.
#
# Verifies, in order:
#   1. System file `cursor.size = 48`, Adwaita installed → the boot line
#      `cursor: theme Adwaita size 48 (/etc/swc/config.json)`; a spawned
#      process sees `XCURSOR_SIZE=48`, `XCURSOR_THEME=Adwaita`.
#   2. overrides.json `cursor.size 32` + `reload-config` → `reload-config:
#      cursor theme Adwaita size 48 → theme Adwaita size 32`; a new spawn
#      writes 32.
#   3. overrides.json `cursor.theme "nonexistent"` + `reload-config` → rc 1,
#      the reply `applied; not applied` names the theme; the
#      not-loaded line `keeping theme Adwaita size 32` (the running cursor),
#      the reload applied (not the failed line), a spawn still sees
#      Adwaita 32, the compositor still active.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export XCURSOR_PATH=/run/current-system/sw/share/icons
    exec ${compositorPackage}/bin/compositor
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

  # What a process swc spawns sees, one file per spawn.
  envProbe = pkgs.writeShellScript "xcursor-probe" ''
    n=$(date +%s%N)
    echo "$XCURSOR_THEME $XCURSOR_SIZE" > /run/user/1000/xs.$n.tmp
    mv /run/user/1000/xs.$n.tmp /run/user/1000/xs.$n
  '';

  overridesPath = "/home/testuser/.config/swc/overrides.json";
  json = name: v: pkgs.writeText name (builtins.toJSON v);
  sizeOverrides    = json "overrides-size.json"    { cursor = { size = 32; }; };
  missingOverrides = json "overrides-missing.json" { cursor = { theme = "nonexistent"; }; };
in
pkgs.testers.runNixOSTest {
  name = "cursor-config-test";

  nodes.machine = { pkgs, ... }: {
    imports = [ ../nix/modules/desktop-config.nix ];

    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      swcmsgPackage
      pkgs.adwaita-icon-theme
    ];

    swc.desktop = {
      enable        = true;
      package       = compositorPackage;
      swcmsgPackage = swcmsgPackage;
      user          = "testuser";
      idle.timeoutSeconds = 0;
      cursor.theme  = "Adwaita";
      cursor.size   = 48;
    };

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
      description = "Scala Compositor";
      after    = [ "systemd-user-sessions.service" ];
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
        SyslogIdentifier = "compositor";
      };
    };
  };

  testScript = ''
    import shlex

    OV = "${overridesPath}"

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    def wait_log(needle, timeout=15):
        machine.wait_until_succeeds(
            f"journalctl -t compositor --no-pager -o cat | grep -qF -- {shlex.quote(needle)}", timeout=timeout)

    def put(src):
        machine.succeed(f"install -D -m 0644 -o testuser -g users {src} {OV}")

    def as_user(cmd):
        return machine.succeed(f"su - testuser -c {shlex.quote(cmd)}")

    def spawn_sees():
        machine.succeed("rm -f /run/user/1000/xs.*")
        as_user("${swcmsg} spawn ${envProbe}")
        machine.wait_until_succeeds("ls /run/user/1000/xs.* | grep -v tmp", timeout=15)
        got = machine.succeed("cat /run/user/1000/xs.*").strip()
        machine.log(f"spawned process sees XCURSOR_THEME/SIZE: {got}")
        return got

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("systemctl list-jobs | grep -q 'No jobs'", timeout=60)
    machine.succeed("grep -qE '\"size\": *48' /etc/swc/config.json")
    machine.succeed("test -d /run/current-system/sw/share/icons/Adwaita/cursors")

    # ── (1) system file: Adwaita 48 at boot, exported to a spawn ────────
    machine.succeed("systemctl start compositor")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    wait_log("[compositor] cursor: theme Adwaita size 48 (/etc/swc/config.json)")
    assert "not loaded" not in swc_log(), swc_log()
    assert spawn_sees() == "Adwaita 48"

    # ── (2) overrides size 32 + reload-config → manager replaced ────────
    put("${sizeOverrides}")
    as_user("${swcmsg} reload-config")
    wait_log("[compositor] reload-config: cursor theme Adwaita size 48 → theme Adwaita size 32")
    assert spawn_sees() == "Adwaita 32"

    # ── (3) a theme that is not installed: logged, previous kept ───────
    put("${missingOverrides}")
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    machine.log(f"apply-time failure: reload-config rc {rc}: {out}")
    assert rc == 1, out
    assert "applied; not applied" in out and "nonexistent" in out, out
    assert "running configuration kept" not in out, out
    wait_log("[compositor] cursor: theme 'nonexistent' not loaded; keeping theme Adwaita size 32")
    assert "running configuration kept" not in swc_log(), swc_log()
    assert spawn_sees() == "Adwaita 32"
    machine.succeed("systemctl is-active --quiet compositor")
    machine.log("unloadable theme logged; previous cursor kept, compositor active")
  '';
}
