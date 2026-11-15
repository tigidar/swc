{ pkgs, compositorPackage, strutPackage, ... }:

# Backlog entry strut-memory-suffix-rendered:
# the memory slot's ` swap U/TG` suffix (MemFormat.compactSuffix) reaches the
# screen once the guest has a swap device, and leaves it when the device goes.
#
# 2026-11-07: under the default format (`mem: {used} /
# {total}`), `used`/`total` are in `state.fields` from strut's very first
# tick, so `WidgetConfig.liveText` never falls back to the family's compact
# text (the thing that carries `MemFormat.compactSuffix`) — the suffix never
# reaches the screen with the default format, swap device or not. This is
# by design: the swap suffix is opt-in, only through an
# explicit `format` naming `{swap_used}`/`{swap_total}`. The fixture's
# `widgets[]` entry now carries that explicit `format`, so the slot renders
# through `Format.render` (`MemFormat.fields`) instead of the family's
# compact text.
#
# Headless compositor (1920x1080, pixman) in a VM, because the VM is where a
# real `/proc/swaps` row can be made: a 64 MiB swap file, `swapon`/`swapoff`.
# The packaged strut runs with `--no-status` and the memory-only fixture
# below, so the only Clock.Fg (cd d6 f4) text in the panel rows 0..31 is the
# memory slot. Oracle, per `grim -o HEADLESS-1` shot (clock-colour columns
# split at gaps of >= 28 empty columns, as widget-config-test.sh does), kept
# relative rather than absolute because `used`/`total` (always rendered) vary
# with the guest's own memory size:
#
#   1. No swap (`/proc/swaps` has only its header): exactly 1 run, width `w0`
#      — `MemFormat.sizedPair` renders the exact-zero `swap_used`/`swap_total`
#      bare, so the suffix text is `swap 0/0`.
#   2. After `swapon`: exactly 1 run, at least `w0 + 2 * cell` — `swap_total`
#      becomes `64M` (two more characters than `0`; `swap_used` stays `0`,
#      nothing is actually paged in) while `used`/`total` are unaffected
#      (MemReader re-reads /proc/meminfo every tick).
#   3. After `swapoff`: exactly 1 run, at most `w0 + cell` again (one cell of
#      slack for a `used`/`total` digit that rounds differently between the
#      two samples).

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=1
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  strutConfig = pkgs.writeText "strut-memory-only.json" ''
    {"widgets":[{"kind":"memory","format":"mem: {used} / {total} swap {swap_used}/{swap_total}"}]}
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately, with a
  # memory-only widgets[] list.
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    export XDG_CONFIG_HOME=/tmp/strut-memory-config
    mkdir -p "$XDG_CONFIG_HOME/strut"
    cp ${strutConfig} "$XDG_CONFIG_HOME/strut/config.json"
    setsid ${strutPackage}/bin/strut --no-status > /tmp/strut.log 2>&1 < /dev/null &
  '';

  # Prints the clock-colour runs of the panel rows as "<first>-<last> ...".
  panelRuns = pkgs.writeShellScript "panel-runs" ''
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
          $0 == " cd d6 f4" { lit[(NR - 1) % w] = 1 }
          END {
            first = -1; last = -1; out = ""
            for (x = 0; x < w; x++) {
              if (!(x in lit)) continue
              if (first >= 0 && x - last - 1 >= 28) { out = out first "-" last " "; first = -1 }
              if (first < 0) first = x
              last = x
            }
            if (first >= 0) out = out first "-" last
            print out
          }'
    rm -f "$shot"
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-memory-suffix-rendered-test";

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
      description = "Scala Compositor (strut memory suffix test)";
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

    cell = 16

    def runs():
      out = machine.succeed("su - testuser -c '${panelRuns}'").strip()
      return out.split() if out else []

    def width(run):
      first, last = run.split("-")
      return int(last) - int(first) + 1

    def wait_runs(ok, what):
      rs = []
      for _ in range(40):
        rs = runs()
        if len(rs) == 1 and ok(width(rs[0])):
          return rs
        time.sleep(0.25)
      raise Exception(f"{what}: panel runs {rs}")

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=30)
    machine.succeed("pgrep compositor")
    machine.succeed("test $(wc -l < /proc/swaps) -eq 1")

    machine.succeed("su - testuser -c '${strutBgRunner}'")
    machine.wait_until_succeeds("grep -qF '[strut] top panel 1920x32' /tmp/strut.log", timeout=15)

    # 1. No swap device: baseline width, whatever `used`/`total` render as
    #    plus the bare `swap 0/0` suffix.
    before = wait_runs(lambda w: True, "initial: expected exactly 1 run")
    w0 = width(before[0])
    machine.log(f"no swap: memory run {before[0]} ({w0} px)")

    # 2. A 64 MiB swap file: `swap_total` goes from `0` to `64M`, >= 2 cells wider.
    machine.succeed(
      "dd if=/dev/zero of=/swapfile bs=1M count=64 status=none"
      " && chmod 600 /swapfile && mkswap /swapfile >/dev/null && swapon /swapfile")
    machine.succeed("grep -q '^/swapfile' /proc/swaps")
    after = wait_runs(lambda w: w >= w0 + 2 * cell, f"swap on: expected 1 run >= {w0 + 2 * cell} px")
    w1 = width(after[0])
    machine.log(f"swap on: memory run {after[0]} ({w1} px, +{w1 - w0})")

    # 3. swapoff: back within 1 cell of the baseline.
    machine.succeed("swapoff /swapfile")
    gone = wait_runs(lambda w: w <= w0 + cell, f"swap off: expected 1 run <= {w0 + cell} px")
    w2 = width(gone[0])
    machine.log(f"swap off: memory run {gone[0]} ({w2} px)")

    machine.succeed("pgrep -x strut")
    machine.log(f"strut memory suffix: {w0} px without swap, {w1} px with /swapfile, {w2} px after swapoff")
  '';
}
