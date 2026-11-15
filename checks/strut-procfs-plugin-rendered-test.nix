{ pkgs, compositorPackage, strutPackage, ... }:

# Backlog entry strut-procfs-plugin-rendered: a
# `readonly` plugin reading `/proc/loadavg` through the `strut:widget/procfs`
# host import reaches the screen, and the real `/etc/strut/policy.json`
# (no `$STRUT_POLICY` override) withholding `loadavg` turns the
# slot into the host's `!load` placeholder — at the next start, not before.
#
# The plugin is checks/procfs-load.wat, a WAT stand-in for the SDK's Load
# (same contract: `widget-readonly@0.2.0`, `load <1-min load>` in `fg`,
# `init` fails with `procfs loadavg: <host error>`); the SDK's own build is
# sbt outside any derivation, so it cannot enter a hermetic check.
#
# Headless compositor (1920x1080, pixman) in a VM; the packaged strut with
# `--no-status --log-plugins` and `{"widgets":[],"plugins":[{"name":"load",
# "path":<load.wasm>,"tier":"readonly","preopen":[]}]}`, so the plugin slot is
# the only text in the panel rows 0..31. `"preopen":[]`, not an absent key:
# an absent key gets ReadonlyDefault, whose `/proc/asound` does
# not resolve on this sound-less VM (`dead: preopen refused: /proc/asound:
# does not resolve`), and procfs needs no directory grant anyway. Oracle, per `grim -o HEADLESS-1`
# shot, counting fg (cd d6 f4) and error (f3 8b a8) pixels in those rows:
#
#   1. No /etc/strut/policy.json: fg > 0, error = 0; strut's stderr has
#      `[plugin load] render 1 draws` and no `not allowed`.
#   2. /etc/strut/policy.json = {"plugins":{"procfs":["stat"]}} written while
#      strut runs, one poll period (5 s) later: still fg > 0, error = 0 and no
#      `not allowed` — the cap is read once at start-up.
#   3. strut restarted: error > 0, fg = 0 (`!load`); stderr has `[plugin
#      load] procfs loadavg: not allowed` and `[plugin load] failed: init
#      failed: procfs loadavg: not allowed`, and no render line.

let
  # The cap phase 3 starts under: `procfs` without `loadavg`.
  policyJson = pkgs.writeText "strut-policy.json" ''
    {"plugins":{"procfs":["stat"]}}
  '';

  loadWasm = pkgs.runCommand "strut-procfs-load-wasm" {
    nativeBuildInputs = [ pkgs.wasm-tools ];
  } ''
    mkdir -p $out
    wasm-tools component embed ${../strut/wit} --world widget-readonly ${./procfs-load.wat} -o $TMPDIR/load.core.wasm
    wasm-tools component new $TMPDIR/load.core.wasm -o $out/load.wasm
  '';

  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=1
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  strutConfig = pkgs.writeText "strut-procfs-plugin.json" ''
    {"widgets":[],"plugins":[{"name":"load","path":"${loadWasm}/load.wasm","tier":"readonly","preopen":[]}]}
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately; stderr to $1.
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    export XDG_CONFIG_HOME=/tmp/strut-procfs-config
    mkdir -p "$XDG_CONFIG_HOME/strut"
    cp ${strutConfig} "$XDG_CONFIG_HOME/strut/config.json"
    setsid ${strutPackage}/bin/strut --no-status --log-plugins > "$1" 2>&1 < /dev/null &
  '';

  # Prints "<fg pixels> <error pixels> <first fg column> <last fg column>"
  # for the panel rows (-1 -1 without fg pixels).
  panelPixels = pkgs.writeShellScript "panel-pixels" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.grim pkgs.coreutils pkgs.gawk ]}
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    width=1920
    thickness=32
    shot=$(mktemp --suffix=.ppm)
    grim -t ppm -o HEADLESS-1 "$shot"
    header=$(head -n 3 "$shot" | wc -c)
    dd if="$shot" iflag=skip_bytes,count_bytes skip="$header" count=$((width * thickness * 3)) status=none \
      | od -An -v -tx1 -w3 \
      | awk -v w="$width" '
          BEGIN { fg = 0; er = 0; first = -1; last = -1 }
          $0 == " cd d6 f4" { fg++; x = (NR - 1) % w
                              if (first < 0 || x < first) first = x
                              if (x > last) last = x }
          $0 == " f3 8b a8" { er++ }
          END { print fg, er, first, last }'
    rm -f "$shot"
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-procfs-plugin-rendered-test";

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
      description = "Scala Compositor (strut procfs plugin test)";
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

    def pixels():
      fg, er, first, last = machine.succeed("su - testuser -c '${panelPixels}'").split()
      return int(fg), int(er), f"{first}-{last}"

    def wait_pixels(ok, what):
      px = None
      for _ in range(40):
        px = pixels()
        if ok(px[0], px[1]):
          return px
        time.sleep(0.25)
      raise Exception(f"{what}: fg/error pixels {px}")

    def start(log):
      machine.succeed(f"su - testuser -c '${strutBgRunner} {log}'")
      machine.wait_until_succeeds(f"grep -qF '[strut] top panel 1920x32' {log}", timeout=15)

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=30)
    machine.succeed("pgrep compositor")
    machine.succeed("test ! -e /etc/strut/policy.json")

    # 1. No policy file: the plugin reads loadavg and draws `load N.NN` in fg.
    start("/tmp/strut1.log")
    machine.wait_until_succeeds("grep -q '^\\[plugin load\\] render 1 draws ' /tmp/strut1.log", timeout=15)
    fg1, er1, span1 = wait_pixels(lambda fg, er: fg > 0 and er == 0, "no policy: expected fg > 0, error = 0")
    machine.fail("grep -q 'not allowed' /tmp/strut1.log")
    machine.log(f"no policy: load slot fg {fg1} px at columns {span1}, error {er1}")

    # 2. The cap written while strut runs: read once at start-up, so nothing changes.
    machine.succeed("install -D -m 644 ${policyJson} /etc/strut/policy.json")
    time.sleep(6)
    fg2, er2, span2 = wait_pixels(lambda fg, er: fg > 0 and er == 0, "policy without restart: expected the reading in place")
    machine.fail("grep -q 'not allowed' /tmp/strut1.log")
    machine.log(f"policy, no restart: fg {fg2} px at columns {span2}, error {er2}")

    # 3. Restarted under the cap: `!load` in the error slot colour.
    machine.succeed("pkill -x strut")
    machine.wait_until_fails("pgrep -x strut", timeout=10)
    start("/tmp/strut2.log")
    machine.wait_until_succeeds(
      "grep -qx '\\[plugin load\\] failed: init failed: procfs loadavg: not allowed' /tmp/strut2.log", timeout=15)
    machine.succeed("grep -qx '\\[plugin load\\] procfs loadavg: not allowed' /tmp/strut2.log")
    machine.fail("grep -q '^\\[plugin load\\] render ' /tmp/strut2.log")
    fg3, er3, _ = wait_pixels(lambda fg, er: er > 0 and fg == 0, "policy after restart: expected the !load placeholder")
    machine.log(f"policy, restarted: error {er3} px (!load), fg {fg3}")

    machine.succeed("pgrep -x strut")
    machine.log(f"strut procfs plugin: fg {fg1} px without a policy, fg {fg2} px after writing it, error {er3} px after the restart")
  '';
}
