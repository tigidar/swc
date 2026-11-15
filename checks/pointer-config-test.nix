{ pkgs, compositorPackage, swcmsgPackage, ... }:

# `pointer.{accelProfile,accelSpeed,leftHanded}` and
# `touchpad.{tapping,disableWhileTyping}` of the config file reach every
# libinput pointer at add and on `reload-config`. The QEMU PS/2 mouse (real
# libinput device, `strut-pointer-click-test.nix`'s `vmport=off` shape) —
# not the `zwlr_virtual_pointer_v1` of `focus-cue-test.nix`'s `ptr` mode,
# which is not a libinput device and would always report "unsupported".
#
# Verifies, in order:
#   1. System file `pointer.leftHanded = true`, `pointer.accelProfile =
#      "flat"` → the add line names `left_handed=on` and either
#      `accel=flat/…` (the device supports a profile) or `accel=unsupported/…`
#      (it does not); one deco-client window covers the whole output, a
#      real left click on it (QEMU monitor `mouse_button`) reports
#      `BTN_RIGHT` (273): left and right are swapped.
#   2. overrides.json `{"pointer":{"leftHanded":false}}` + `reload-config`
#      → the line now names `left_handed=off`, no compositor restart; a
#      left click reports `BTN_LEFT` (272).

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

  overridesPath = "/home/testuser/.config/swc/overrides.json";
  json = name: v: pkgs.writeText name (builtins.toJSON v);
  leftHandedOffOverrides = json "overrides-left-handed-off.json" { pointer = { leftHanded = false; }; };

  xdgShellXml = "${pkgs.wayland-protocols}/share/wayland-protocols/stable/xdg-shell/xdg-shell.xml";
  decoXml = "${pkgs.wayland-protocols}/share/wayland-protocols/unstable/xdg-decoration/xdg-decoration-unstable-v1.xml";
  vptrXml = "${pkgs.wlr-protocols}/share/wlr-protocols/unstable/wlr-virtual-pointer-unstable-v1.xml";

  decoClient = pkgs.runCommandCC "deco-client" {
    nativeBuildInputs = [ pkgs.pkg-config pkgs.wayland-scanner ];
    buildInputs = [ pkgs.wayland ];
  } ''
    mkdir -p $out/bin gen
    for x in ${xdgShellXml} ${decoXml} ${vptrXml}; do
      n=$(basename $x .xml)
      wayland-scanner client-header $x gen/$n-client-protocol.h
      wayland-scanner private-code $x gen/$n-protocol.c
    done
    cc -o $out/bin/deco-client ${./deco-client.c} gen/*-protocol.c \
      -Igen $(pkg-config --cflags --libs wayland-client)
  '';

  startClient = pkgs.writeShellScript "start-deco-client" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    name="$1"; shift
    ${pkgs.util-linux}/bin/setsid ${decoClient}/bin/deco-client "$@" > /tmp/$name.out 2>&1 &
    echo $! > /tmp/$name.pid
  '';
in
pkgs.testers.runNixOSTest {
  name = "pointer-config-test";

  nodes.machine = { pkgs, ... }: {
    imports = [ ../nix/modules/desktop-config.nix ];

    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
      # HMP mouse_move/mouse_button go to the PS/2 mouse; with vmport on the
      # guest's vmmouse driver takes that device over and drops the packets
      # (strut-pointer-click-test.nix).
      "-machine" "vmport=off"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [ compositorPackage swcmsgPackage ];

    swc.desktop = {
      # The module's default theme (Adwaita) is not on this VM's search path; every reload would fail on it.
      cursor.theme  = "default";
      enable  = true;
      package = compositorPackage;
      swcmsgPackage = swcmsgPackage;
      user    = "testuser";
      idle.timeoutSeconds = 0;
      pointer.leftHanded = true;
      pointer.accelProfile = "flat";
    };

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
    };

    systemd.tmpfiles.rules = [ "d /run/user/1000 0700 testuser testuser -" ];

    security.pam.services.compositor.startSession = true;

    systemd.services.compositor = {
      description = "Scala Compositor (pointer config)";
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
        SyslogIdentifier = "compositor";
      };
    };
  };

  testScript = ''
    import re
    import shlex
    import time

    OV = "${overridesPath}"

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    def wait_log(pattern, timeout=15):
        machine.wait_until_succeeds(
            f"journalctl -t compositor --no-pager -o cat | grep -qE -- {shlex.quote(pattern)}", timeout=timeout)

    def pointer_lines(needle):
        # Device names hold spaces ("ImExPS/2 Generic Explorer Mouse"), so
        # the name is "[^:]+", not "\S+"; the most recent lines (one per
        # tracked pointer) are the ones reload-config just produced.
        lines = [l for l in re.findall(r"^\[compositor\] pointer [^:]+: .*$", swc_log(), re.MULTILINE) if needle in l]
        assert lines, f"no pointer device log line with {needle!r} yet:\n{swc_log()}"
        return lines

    def put(src):
        machine.succeed(f"install -D -m 0644 -o testuser -g users {src} {OV}")

    def as_user(cmd):
        return machine.succeed(f"su - testuser -c {shlex.quote(cmd)}")

    def out(name):
        return machine.succeed(f"cat /tmp/{name}.out")

    def wait_out(name, pattern, timeout=15):
        machine.wait_until_succeeds(f"grep -qE -- {shlex.quote(pattern)} /tmp/{name}.out", timeout=timeout)

    def click():
        machine.send_monitor_command("mouse_button 1")
        machine.send_monitor_command("mouse_button 0")

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("systemctl list-jobs | grep -q 'No jobs'", timeout=60)

    # ── (1) system file: leftHanded true, accelProfile flat ─────────────
    machine.succeed("systemctl start compositor")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=30)
    wait_log(r"^\[compositor\] pointer [^:]+: .*left_handed=on.*$")
    lines1 = pointer_lines("left_handed=on")
    for l in lines1:
        assert re.search(r"accel=(flat|unsupported)/\S+", l), f"no accel token in: {l}"
    machine.log("add: " + " | ".join(lines1))

    as_user("${startClient} a window a nobind")
    wait_out("a", "^MAPPED$")

    # Clamp the cursor onto the (single, full-screen) window, then click.
    machine.send_monitor_command("mouse_move -5000 -5000")
    time.sleep(0.3)
    machine.send_monitor_command("mouse_move 1 1")
    time.sleep(0.3)
    click()
    wait_out("a", r"^BUTTON [0-9-]+ [0-9-]+ 273$")
    machine.log(f"left click, leftHanded=true: {out('a').strip().splitlines()[-1]}")

    # ── (2) overrides leftHanded=false + reload-config: no restart ──────
    put("${leftHandedOffOverrides}")
    as_user("${swcmsg} reload-config")
    wait_log(r"^\[compositor\] pointer [^:]+: .*left_handed=off.*$")
    lines2 = pointer_lines("left_handed=off")
    for l in lines2:
        assert re.search(r"accel=(flat|unsupported)/\S+", l), f"no accel token in: {l}"
    machine.log("reload: " + " | ".join(lines2))

    click()
    wait_out("a", r"^BUTTON [0-9-]+ [0-9-]+ 272$")
    machine.log(f"left click, leftHanded=false: {out('a').strip().splitlines()[-1]}")

    machine.succeed("systemctl is-active --quiet compositor")
    assert "running configuration kept" not in swc_log(), swc_log()
    machine.log("leftHanded applied at add and live on reload-config, no restart")
  '';
}
