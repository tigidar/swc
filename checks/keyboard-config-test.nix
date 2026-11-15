{ pkgs, compositorPackage, swcmsgPackage, ... }:

# `keyboard.xkb` and `keyboard.repeat` of the config file reach
# every keyboard at add and on `reload-config`. The systemd-service launch
# model of `checks/live-tunables-test.nix` (TTY/PAM, `SyslogIdentifier` +
# `journalctl -t`); the QEMU keyboard is a physical libinput keyboard.
#
# Verifies, in order:
#   1. System file `keyboard.xkb.layout = "de"`, `repeat.rate = 40` → the
#      add line `keyboard: xkb de options '' repeat 40/600`; QEMU `send_key("y")`
#      into `wev` → keysym `z` (the German QWERTZ swap).
#   2. overrides.json `{"keyboard":{"xkb":{"layout":"us"}}}` + `reload-config`
#      → `keyboard: xkb us …`; `send_key("y")` → keysym `y`.
#   3. overrides.json `"layout":"nonexistent"` + `reload-config` → rc 1, the
#      reply `applied; not applied` names the layout; the
#      rejected line `… keeping the previous keymap`, the reload applied
#      (not the failed line): the keyboard still types `y`.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    exec ${compositorPackage}/bin/compositor
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

  # Line-buffered, so each key event reaches the file as it happens.
  wevLogger = pkgs.writeShellScript "wev-log" ''
    exec ${pkgs.coreutils}/bin/stdbuf -oL ${pkgs.wev}/bin/wev > /run/user/1000/wev.log 2>&1
  '';

  overridesPath = "/home/testuser/.config/swc/overrides.json";
  json = name: v: pkgs.writeText name (builtins.toJSON v);
  usOverrides      = json "overrides-us.json"      { keyboard = { xkb = { layout = "us"; }; }; };
  invalidOverrides = json "overrides-invalid.json" { keyboard = { xkb = { layout = "nonexistent"; }; }; };
in
pkgs.testers.runNixOSTest {
  name = "keyboard-config-test";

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
      pkgs.wev
    ];

    swc.desktop = {
      # The module's default theme (Adwaita) is not on this VM's search path; every reload would fail on it.
      cursor.theme  = "default";
      enable        = true;
      package       = compositorPackage;
      swcmsgPackage = swcmsgPackage;
      user          = "testuser";
      idle.timeoutSeconds = 0;
      keyboard.xkb.layout = "de";
      keyboard.repeat.rate = 40;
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
    WEV = "/run/user/1000/wev.log"

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    def wait_log(needle, timeout=15):
        machine.wait_until_succeeds(
            f"journalctl -t compositor --no-pager -o cat | grep -qF -- {shlex.quote(needle)}", timeout=timeout)

    def put(src):
        machine.succeed(f"install -D -m 0644 -o testuser -g users {src} {OV}")

    def as_user(cmd):
        return machine.succeed(f"su - testuser -c {shlex.quote(cmd)}")

    def syms(sym):
        # wev: `sym: z            (122), utf8: 'z'` under each wl_keyboard key event.
        return int(machine.succeed(f"grep -cE 'sym: {sym} +\\(' {WEV} || true"))

    def type_y_expect(sym):
        before = syms(sym)
        machine.send_key("y")
        machine.wait_until_succeeds(f"[ $(grep -cE 'sym: {sym} +\\(' {WEV}) -gt {before} ]", timeout=15)
        machine.log(f"send_key y -> keysym {sym}")

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("systemctl list-jobs | grep -q 'No jobs'", timeout=60)
    machine.succeed("grep -qE '\"layout\": *\"de\"' /etc/swc/config.json")

    # ── (1) system file de, repeat 40 → applied at keyboard add ─────────
    machine.succeed("systemctl start compositor")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    wait_log("[compositor] keyboard: xkb de options ''' repeat 40/600")
    as_user("${swcmsg} spawn ${wevLogger}")
    machine.wait_until_succeeds(f"grep -q 'wl_keyboard' {WEV}", timeout=30)
    machine.wait_until_succeeds(f"grep -q 'enter' {WEV}", timeout=30)
    type_y_expect("z")

    # ── (2) overrides back to us + reload-config → y ────────────────────
    put("${usOverrides}")
    as_user("${swcmsg} reload-config")
    wait_log("[compositor] keyboard: xkb us options ''' repeat 40/600")
    type_y_expect("y")

    # ── (3) a layout libxkbcommon rejects: logged, previous keymap kept ─
    put("${invalidOverrides}")
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    machine.log(f"apply-time failure: reload-config rc {rc}: {out}")
    assert rc == 1, out
    assert "applied; not applied" in out and "nonexistent" in out, out
    assert "running configuration kept" not in out, out
    wait_log("[compositor] keyboard: xkb layout 'nonexistent' variant ''' rejected; keeping the previous keymap")
    assert "running configuration kept" not in swc_log(), swc_log()
    type_y_expect("y")
    machine.succeed("systemctl is-active --quiet compositor")
    machine.log("rejected layout logged; keyboard still types y")
  '';
}
