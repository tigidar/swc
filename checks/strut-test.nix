{ pkgs, compositorPackage, strutPackage, ... }:

# Headless check that strut docks correctly on every edge.
#
# Oracle: for each of top/bottom/left/right, the compositor logs the new
# layer surface ("[layer-shell] new surface: strut") and strut itself
# reports the configured size it was handed back ("[strut] <edge> panel
# WxH, exclusive zone Z"). With a single 1920x1080 headless output and the
# default 32px thickness, the anchor contract (core.panel.Panel) pins the
# expected WxH per edge: top/bottom get the full output width and 32px
# thickness; left/right get 32px thickness and the full output height.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=1
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately; strut
  # blocks forever in its dispatch loop once docked. $1 = edge, $2 = log file.
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    setsid ${strutPackage}/bin/strut --edge "$1" > "$2" 2>&1 < /dev/null &
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-test";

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
      description = "Scala Compositor (strut test)";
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
    import re

    machine.wait_for_unit("multi-user.target")
    machine.sleep(5)

    # ── Verify compositor is running ─────────────────────────────────
    machine.succeed("pgrep compositor")
    machine.succeed("test -S /run/user/1000/wayland-0")
    machine.log("Compositor is up (1 headless output, 1920x1080)")

    # edge -> expected (width, height, exclusive zone) per core.panel.Panel:
    # thickness defaults to 32; top/bottom anchor the full output width,
    # left/right the full output height.
    edges = {
      "top":    (1920, 32, 32),
      "bottom": (1920, 32, 32),
      "left":   (32, 1080, 32),
      "right":  (32, 1080, 32),
    }

    for i, (edge, (w, h, zone)) in enumerate(edges.items()):
      strut_log = f"/tmp/strut-{edge}.log"
      machine.succeed(f"su - testuser -c '${strutBgRunner} {edge} {strut_log}'")

      # strut blocks in its dispatch loop once it is up; wait for the panel
      # line rather than for the process to exit.
      machine.wait_until_succeeds(f"grep -q '\\[strut\\]' {strut_log}", timeout=15)
      strut_out = machine.succeed(f"cat {strut_log}")
      machine.log(f"strut --edge {edge}: {strut_out.strip()}")

      m = re.search(r"\[strut\] (\w+) panel (\d+)x(\d+), exclusive zone (-?\d+)", strut_out)
      assert m, f"no '[strut] ... panel WxH' line for edge {edge}: {strut_out}"
      got_edge, got_w, got_h, got_zone = m.group(1), int(m.group(2)), int(m.group(3)), int(m.group(4))
      assert got_edge == edge, f"edge {edge}: strut reported edge {got_edge}"
      assert (got_w, got_h, got_zone) == (w, h, zone), (
          f"edge {edge}: expected {w}x{h} zone {zone}, got {got_w}x{got_h} zone {got_zone}"
      )
      machine.log(f"edge {edge}: configured size {got_w}x{got_h}, zone {got_zone} — OK")

      # Compositor side: the layer surface was created and named "strut".
      comp_log = machine.succeed("cat /run/user/1000/compositor.log")
      surf_count = comp_log.count("[layer-shell] new surface: strut")
      assert surf_count >= i + 1, (
          f"edge {edge}: expected >= {i + 1} 'new surface: strut' log lines, got {surf_count}"
      )
      machine.log(f"edge {edge}: compositor logged the layer surface ({surf_count} so far)")

      # Tear down this edge's strut before starting the next one. The
      # bracketed first letter keeps the pattern from matching the driver's
      # own shell, whose command line carries the pattern text (a plain
      # 'strut --edge' made pkill SIGTERM that shell: exit 143).
      machine.succeed("pkill -f '[s]trut --edge' || true")
      machine.wait_until_fails(f"pgrep -f '[s]trut --edge {edge}'", timeout=10)

    machine.succeed("pgrep compositor")
    machine.log("All strut edge checks passed!")
  '';
}
