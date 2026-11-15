{ pkgs, compositorPackage, swcmsgPackage, ... }:

# The packaged `swc.desktop` module (nix/modules/desktop-config.nix)
# writes `settings.windowRules` into /etc/swc/config.json, and `reload-config`
# after an edit of the per-user overrides file changes the rule in
# effect.
#
# Boot: windowRules = [{ appIdPattern = "^foot$"; workspace = 2; follow = true; }]
# — spawning foot (app id "foot") switches the output to workspace 2
# (`get-status` reports it active). The window is closed and the compositor
# switched back to workspace 1.
#
# Reload: overrides.json drops `follow` from the same rule; after
# `reload-config`, a freshly spawned foot lands on workspace 2 (still
# matched) but the active workspace stays 1 — today's HideWindow behaviour,
# unchanged by a rule with no `follow`.

let
  overridesPath = "/home/testuser/.config/swc/overrides.json";

  noFollowOverrides = pkgs.writeText "overrides-no-follow.json" (builtins.toJSON {
    windowRules = [{ appIdPattern = "^foot$"; workspace = 2; }];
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
  name = "window-rules-vm-test";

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
      pkgs.foot
    ];

    fonts.packages = [ pkgs.dejavu_fonts ];

    swc.desktop = {
      # The module's default theme (Adwaita) is not on this VM's search path; every reload would fail on it.
      cursor.theme  = "default";
      enable        = true;
      package       = compositorPackage;
      swcmsgPackage = swcmsgPackage;
      user          = "testuser";
      # The file's `terminal` wins over COMPOSITOR_TERM.
      terminal      = "${pkgs.foot}/bin/foot";
      windowRules = [{ appIdPattern = "^foot$"; workspace = 2; follow = true; }];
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
      wantedBy = [ "multi-user.target" ];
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
    OV = "${overridesPath}"

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)

    # ── boot: the module wrote windowRules into /etc/swc/config.json ────
    cfg = machine.succeed("cat /etc/swc/config.json")
    assert '"windowRules"' in cfg, cfg
    assert '"^foot$"' in cfg, cfg
    assert '"follow": true' in cfg, cfg
    assert "config: windowRules 1 entries" in swc_log(), swc_log()

    # ── boot: follow switches the output to workspace 2 ─────────────────
    machine.succeed("su - testuser -c '${swcmsg} spawn ${pkgs.foot}/bin/foot --app-id=foot'")
    machine.wait_until_succeeds("pgrep foot", timeout=30)
    machine.wait_until_succeeds(
        "su - testuser -c '${swcmsg} get-status' | grep -q '\"activeWorkspace\":2'", timeout=30)

    # ── close the window, switch back to workspace 1 ───────────────────
    machine.succeed("pkill -9 -x foot")
    machine.wait_until_succeeds("! pgrep -x foot", timeout=30)
    machine.succeed("su - testuser -c '${swcmsg} switch-workspace 1'")
    machine.wait_until_succeeds(
        "su - testuser -c '${swcmsg} get-status' | grep -q '\"activeWorkspace\":1'", timeout=30)

    # ── reload: overrides.json drops follow; the rule still routes to ──
    # ── workspace 2, but the active workspace does not change on map ───
    # The count is relative: swc-apply-live (desktop-config.nix) may land its
    # own reload-config after the socket is up, so boot alone logs 1 or 2.
    machine.wait_until_succeeds("test \"$(systemctl show -p ExecMainExitTimestampMonotonic --value swc-apply-live)\" -gt 0", timeout=60)
    rules_lines = lambda: swc_log().count("config: windowRules 1 entries")
    before = rules_lines()
    machine.succeed(
        f"install -D -m 0644 -o testuser -g users ${noFollowOverrides} {OV}")
    machine.succeed("su - testuser -c '${swcmsg} reload-config'")
    machine.wait_until_succeeds(
        f"test $(journalctl -t compositor --no-pager -o cat | grep -cF 'config: windowRules 1 entries') -eq {before + 1}",
        timeout=10)

    machine.succeed("su - testuser -c '${swcmsg} spawn ${pkgs.foot}/bin/foot --app-id=foot'")
    machine.wait_until_succeeds(
        "su - testuser -c '${swcmsg} list-windows' | grep -o '\"appId\":\"foot\"' | wc -l | grep -qx 1", timeout=30)
    status = machine.succeed("su - testuser -c '${swcmsg} get-status'")
    assert '"activeWorkspace":1' in status, status
    assert '"occupiedWorkspaces":[2]' in status, status
  '';
}
