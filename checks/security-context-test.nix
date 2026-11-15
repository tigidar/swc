{ pkgs, compositorPackage, ... }:

# A client that arrives through a wp_security_context_v1 listening
# socket (what Flatpak and bwrap wrappers hand a sandbox) does not see the
# privileged globals. Full compositor in a VM (headless output, pixman, the
# real wayland-0), SWC_VIRTUAL_INPUT=1 so the virtual input managers exist.
#
# The plain registry (wayland-info, and the probe without a context) lists
# screencopy and gamma control; the probe through its context
# (engine swc-test, app id probe) lists none of the hidden interfaces and still
# lists wl_compositor, xdg_wm_base, wl_seat; the compositor log has one
# `[security-context] … privileged globals hidden` line for it.

let
  scXml = "${pkgs.wayland-protocols}/share/wayland-protocols/staging/security-context/security-context-v1.xml";

  scClient = pkgs.runCommandCC "security-context-client" {
    nativeBuildInputs = [ pkgs.pkg-config pkgs.wayland-scanner ];
    buildInputs = [ pkgs.wayland ];
  } ''
    mkdir -p $out/bin gen
    wayland-scanner client-header ${scXml} gen/security-context-v1-client-protocol.h
    wayland-scanner private-code ${scXml} gen/security-context-v1-protocol.c
    cc -Wall -o $out/bin/security-context-client ${./security-context-client.c} gen/*-protocol.c \
      -Igen $(pkg-config --cflags --libs wayland-client)
  '';

  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=1
    export SWC_VIRTUAL_INPUT=1
    exec ${compositorPackage}/bin/compositor
  '';

  asClient = pkgs.writeShellScript "as-wayland-client" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    exec "$@"
  '';
in
pkgs.testers.runNixOSTest {
  name = "security-context-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [ "-vga" "none" ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [ compositorPackage pkgs.wayland-utils ];

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
    };

    systemd.tmpfiles.rules = [ "d /run/user/1000 0700 testuser testuser -" ];

    security.pam.services.compositor.startSession = true;

    systemd.services.compositor = {
      description = "Scala Compositor (security context)";
      wantedBy = [ "multi-user.target" ];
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
    import json, re

    HIDDEN = [
        "zwlr_screencopy_manager_v1",
        "zwlr_gamma_control_manager_v1",
        "zwlr_layer_shell_v1",
        "ext_session_lock_manager_v1",
        "zwp_virtual_keyboard_manager_v1",
        "zwlr_virtual_pointer_manager_v1",
        "wp_security_context_manager_v1",
    ]
    KEPT = ["wl_compositor", "xdg_wm_base", "wl_seat"]

    def as_user(cmd):
        return machine.succeed(f"su - testuser -c {json.dumps('${asClient} ' + cmd)}")

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=30)

    # ── plain registry: every global, privileged ones included ────────
    info = as_user("wayland-info")
    info_ifaces = sorted(set(re.findall(r"interface: '([^']+)'", info)))
    machine.log("wayland-info interfaces: " + " ".join(info_ifaces))
    plain = as_user("${scClient}/bin/security-context-client").split()
    machine.log("plain registry: " + " ".join(sorted(plain)))
    for iface in ["zwlr_screencopy_manager_v1", "zwlr_gamma_control_manager_v1"]:
        assert iface in info_ifaces, (iface, info_ifaces)
        assert iface in plain, (iface, plain)
    for iface in HIDDEN:
        assert iface in plain, ("absent from the plain registry, the check proves nothing", iface, plain)

    # ── through a security context: the privileged globals are gone ───
    sandboxed = as_user("${scClient}/bin/security-context-client --context").split()
    machine.log("sandboxed registry: " + " ".join(sorted(sandboxed)))
    for iface in HIDDEN:
        assert iface not in sandboxed, (iface, sandboxed)
    for iface in KEPT:
        assert iface in sandboxed, (iface, sandboxed)

    # ── one log line for the sandboxed client ─────────────────────────
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -E "
        "'^\\[security-context\\] client pid [0-9]+ engine=swc-test app=probe: privileged globals hidden$'",
        timeout=10)
    lines = [l for l in swc_log().splitlines() if l.startswith("[security-context]")]
    assert len(lines) == 1, lines
    machine.log("log: " + lines[0])
    machine.succeed("systemctl is-active compositor")
  '';
}
