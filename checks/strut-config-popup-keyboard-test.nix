{ pkgs, compositorPackage, strutPackage, swcmsgPackage, ... }:

# VM gate 17, backlog entry strut-config-popup-keyboard:
# strut's configuration popup driven by a real keyboard.
# strut-config-popup-test.sh covers the same popup headless with synthetic
# `--click gear` / `--key` events; headless swc has no input device, so it
# never shows wl_keyboard focus. Here the gear is clicked with the QEMU PS/2
# mouse (strut-pointer-click-test.nix's feedback steering) and the keys come
# from the QEMU keyboard (`send_key`), so they reach strut as evdev codes
# through libinput and swc's seat.
#
# Oracle:
#   1. "[strut] seat: keyboard bound"; a left click on the gear logs
#      "[strut] config: open, 12 rows" and swc "[layer-shell] new surface:
#      strut-config" — the on_demand surface takes keyboard focus;
#   2. Escape (a key, not a click) logs "[strut] config: closed" and swc
#      "[layer-shell] surface destroyed: strut-config";
#   3. reopened, Super+Return still reaches swc: its terminal (foot) maps,
#      takes keyboard focus, and the popup closes on the focus leave
#      ("[strut] config: closed" a second time);
#   4. reopened, Return on `edge` (top -> bottom), seven Downs and Return
#      on `apply` log "[strut] config: apply, saved <path>" and
#      "[strut] bottom panel <W>x32, exclusive zone 32"; the `strut`
#      section of overrides.json says edge bottom.
#
# NOT WIRED into flake.nix `checks` / VM_CHECKS: red when it was written.
# swc receives the Escape (`onKeyboardKey … keycode=1`) but never sends a
# wl_keyboard.enter to a layer surface — `helper_seat_keyboard_notify_enter`
# is called only for toplevels (Toplevels.scala) and lock surfaces
# (SessionLock.scala), and `helper_layer_surface_get_keyboard_interactive`
# has no caller — so the popup never sees a key. Wire it in (flake.nix +
# VM_CHECKS) with the swc ticket that honours `on_demand` keyboard focus;
# this file is that ticket's oracle.

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export COMPOSITOR_TERM="${pkgs.foot}/bin/foot"
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  # Starts strut detached (setsid) so `su -c` returns immediately, with a
  # writable config dir holding a clock-only widget list.
  strutBgRunner = pkgs.writeShellScript "strut-bg-runner" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WAYLAND_DISPLAY=wayland-0
    export XDG_CONFIG_HOME=/tmp/strut-config
    mkdir -p "$XDG_CONFIG_HOME/strut"
    echo '{"widgets": [{"kind": "clock"}]}' > "$XDG_CONFIG_HOME/strut/config.json"
    setsid ${strutPackage}/bin/strut --log-pointer > /tmp/strut.log 2>&1 < /dev/null &
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-config-popup-keyboard-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
      # HMP mouse_move goes to the PS/2 mouse; with vmport on the guest's
      # vmmouse driver takes that device over and drops the packets.
      "-machine" "vmport=off"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      strutPackage
      swcmsgPackage
      pkgs.foot
    ];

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
      description = "Scala Compositor (strut config popup keyboard test)";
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
    import time

    config = "/tmp/strut-config/swc/overrides.json"

    def dump():
        machine.log(machine.succeed("tail -60 /tmp/strut.log; tail -40 /run/user/1000/compositor.log"))

    def last(pattern):
        return machine.succeed(f"grep -E '{pattern}' /tmp/strut.log | tail -1 || true").strip()

    def pos():
        m = re.search(r"x=(-?[0-9.]+) y=(-?[0-9.]+)", last("^\\[strut\\] pointer (enter|motion) "))
        assert m, "no pointer enter/motion line yet"
        return float(m.group(1)), float(m.group(2))

    def hovered():
        m = re.match(r"^\[strut\] hover: (\S+) repaint ", last("^\\[strut\\] hover: "))
        return m.group(1) if m else "none"

    def move(dx, dy):
        machine.send_monitor_command(f"mouse_move {dx} {dy}")
        time.sleep(0.15)

    def to_mid(h):
        for _ in range(40):
            _, y = pos()
            d = h / 2 - y
            if abs(d) <= 6:
                return
            move(0, int(max(-4, min(4, d))))
        dump()
        raise Exception(f"could not steer the cursor to y={h / 2}, at {pos()}")

    def sweep(target, step):
        for _ in range(400):
            if hovered() == target:
                return
            move(step, 0)
        dump()
        raise Exception(f"never hovered {target}; last hover {hovered()}, cursor {pos()}")

    def wait_count(text, n, path="/tmp/strut.log", timeout=10):
        try:
            machine.wait_until_succeeds(f"test \"$(grep -cF -- '{text}' {path})\" -ge {n}", timeout=timeout)
        except Exception:
            dump()
            raise

    def click():
        machine.send_monitor_command("mouse_button 1")
        machine.send_monitor_command("mouse_button 0")

    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=30)
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    machine.succeed("pgrep compositor")

    # Park the cursor off the bar before strut maps.
    machine.send_monitor_command("mouse_move 0 5000")
    machine.sleep(1)

    machine.succeed("su - testuser -c '${strutBgRunner}'")
    wait_count("[strut] seat: pointer bound", 1, timeout=15)
    wait_count("[strut] seat: keyboard bound", 1, timeout=15)
    panel = last("^\\[strut\\] top panel [0-9]+x[0-9]+")
    m = re.search(r"top panel (\d+)x(\d+)", panel)
    assert m, f"no top panel line: {panel}"
    pw, ph = int(m.group(1)), int(m.group(2))
    machine.sleep(1)

    # 1. The gear is the first slot: clamp to the top-left corner, walk right.
    machine.send_monitor_command("mouse_move -5000 -5000")
    wait_count("[strut] pointer enter x=", 1)
    to_mid(ph)
    sweep("gear", 2)
    machine.log(f"hover: gear at cursor {pos()}, top panel {pw}x{ph}")
    click()
    wait_count("[strut] config: open, 12 rows", 1)
    wait_count("[layer-shell] new surface: strut-config", 1, "/run/user/1000/compositor.log")
    machine.log("gear click -> popup open, strut-config layer surface")

    # 2. Escape from the keyboard closes it.
    machine.send_key("esc")
    wait_count("[strut] config: closed", 1)
    wait_count("[layer-shell] surface destroyed: strut-config", 1, "/run/user/1000/compositor.log")
    machine.log("Escape (real key) -> config: closed")

    # 3. Super+Return reaches swc while the popup is open; the new toplevel
    #    takes focus and the popup closes on the leave.
    click()
    wait_count("[strut] config: open, 12 rows", 2)
    machine.send_key("meta_l-ret")
    try:
        machine.wait_until_succeeds("su - testuser -c '${swcmsg} list-windows' | grep -q '\"mapped\":true'", timeout=30)
    except Exception:
        dump()
        raise
    wait_count("[strut] config: closed", 2)
    machine.log("Super+Return with the popup open -> swc mapped foot, popup closed on focus leave")

    # 4. Reopen, edit edge with Return, seven Downs to apply, Return.
    to_mid(ph)
    sweep("gear", -2)
    click()
    wait_count("[strut] config: open, 12 rows", 3)
    machine.send_key("ret")
    for _ in range(7):
        machine.send_key("down")
    machine.send_key("ret")
    wait_count(f"[strut] config: apply, saved {config}", 1)
    try:
        machine.wait_until_succeeds(f"grep -qE '^\\[strut\\] bottom panel {pw}x{ph}, exclusive zone {ph}$' /tmp/strut.log", timeout=10)
    except Exception:
        dump()
        raise
    machine.succeed(f"grep -q '\"edge\":\"bottom\"' {config}")
    machine.log(machine.succeed("grep -E '^\\[strut\\] (config|seat|bottom panel|top panel)' /tmp/strut.log"))

    machine.succeed("pgrep -x strut")
    machine.succeed("pgrep compositor")
    machine.log("real keyboard: Escape closed the popup, Super+Return reached swc and closed it on focus leave, Return/Down edited edge and applied (bottom panel)")
  '';
}
