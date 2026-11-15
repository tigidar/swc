{ pkgs, compositorPackage, swcmsgPackage, ... }:

# The VM proof that `InputDevices.scala`'s destroy
# listener is now registered for every keyboard, physical or virtual, so a
# real libinput hot-unplug (not just a virtual keyboard's client dying) must
# take the device out of `Server.keyboards` without a crash or a
# use-after-free on shutdown. The NixOS test VM already carries two
# non-removable keyboards at boot (the PS/2 `i8042` one and the test
# driver's own `virtio-keyboard`, confirmed via the kernel log: `AT
# Translated Set 2 keyboard` + `QEMU Virtio Keyboard`); two explicit
# `usb-kbd` devices (`kbd1`, `kbd2`) bring the total to four. `device_del`
# removes each USB one in turn through the QEMU monitor while the
# compositor runs:
#   1. kbd1 gone -> compositor alive, "keyboard gone" logged (4 -> 3), a key
#      still resolves through a surviving keyboard (not the freed one).
#   2. kbd2 gone -> same (3 -> 2), down to the two non-removable keyboards.
#   3. `systemctl stop` with both USB keyboards already unplugged exits 0,
#      no SIGABRT / "dumped" in the unit's journal (the `wlr_keyboard_finish`
#      empty-listener assert, or a dangling `keyboards` entry walked in
#      `shutdown()`, would show up here).

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export COMPOSITOR_AUTOSTART=1
    export COMPOSITOR_TERM="${pkgs.foot}/bin/foot"
    exec ${compositorPackage}/bin/compositor 2>/run/user/1000/compositor.log
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';
in
pkgs.testers.runNixOSTest {
  name = "keyboard-hotunplug-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
      # Two removable USB keyboards, on top of the VM's two non-removable
      # ones (PS/2 + the test driver's virtio-keyboard), so there is always
      # a surviving keyboard once one usb-kbd is gone.
      "-device" "usb-kbd,id=kbd1"
      "-device" "usb-kbd,id=kbd2"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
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
      description = "Scala Compositor (keyboard hot-unplug test)";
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
    import shlex

    LOG = "/run/user/1000/compositor.log"

    def comp_log():
      return machine.succeed(f"cat {LOG}")

    def wait_log(pattern, timeout=20):
      machine.wait_until_succeeds(f"grep -qE -- {shlex.quote(pattern)} {LOG}", timeout=timeout)

    def registered_ptrs(log):
      ptrs = set()
      for l in log.splitlines():
        if "new keyboard registered" in l:
          m = re.search(r"kb=(0x[0-9a-f]+)", l)
          if m:
            ptrs.add(m.group(1))
      return ptrs

    def removed_ptrs(log):
      ptrs = []
      for l in log.splitlines():
        if "keyboard gone" in l:
          m = re.search(r"kb=(0x[0-9a-f]+)", l)
          if m:
            ptrs.append(m.group(1))
      return ptrs

    def key_ptrs(log):
      ptrs = []
      for l in log.splitlines():
        if "onKeyboardKey" in l and "from KbCtx" in l:
          m = re.search(r"kb=(0x[0-9a-f]+)", l)
          if m:
            ptrs.append(m.group(1))
      return ptrs

    def key_event_count():
      out = machine.succeed(f"grep -cE 'onKeyboardKey' {LOG} || true")
      return int(out.strip() or "0")

    machine.wait_for_unit("multi-user.target")
    machine.sleep(5)

    # ── Verify compositor is running with 4 keyboards registered ────────
    machine.succeed("pgrep compositor")
    machine.succeed("test -S /run/user/1000/wayland-0")
    machine.succeed("test -S /run/user/1000/swc.sock")
    machine.log("Compositor and IPC socket are up")

    wait_log(r"^\[compositor\] new keyboard registered: kb=0x[0-9a-f]+ \(total=4\)$")
    log0 = comp_log()
    kb_ptrs = registered_ptrs(log0)
    machine.log(f"Registered keyboards: {kb_ptrs}")
    assert len(kb_ptrs) >= 4, f"expected >= 4 keyboards (PS/2 + virtio-keyboard + kbd1 + kbd2), got {len(kb_ptrs)}: {kb_ptrs}"

    # ── Unplug kbd1 ───────────────────────────────────────────────────
    machine.send_monitor_command("device_del kbd1")
    wait_log(r"^\[compositor\] keyboard gone: kb=0x[0-9a-f]+ \(total=3\)$")
    machine.succeed("pgrep compositor")
    log1 = comp_log()
    gone1 = removed_ptrs(log1)
    assert len(gone1) == 1, f"expected exactly 1 removal line after kbd1 unplug, got {gone1}"
    removed1 = gone1[0]
    assert removed1 in kb_ptrs, f"removed pointer {removed1} was never registered: {kb_ptrs}"
    remaining = kb_ptrs - {removed1}
    machine.log(f"kbd1 unplugged (kb={removed1}), compositor alive, remaining={remaining}")

    # ── A key still reaches a surviving keyboard ────────────────────────
    before1 = key_event_count()
    machine.send_key("a")
    machine.wait_until_succeeds(f"[ $(grep -cE 'onKeyboardKey' {LOG} || true) -gt {before1} ]", timeout=15)
    new_keys1 = key_ptrs(comp_log())[before1:]
    assert new_keys1, "no key event logged after unplugging kbd1"
    for p in new_keys1:
      assert p != removed1, f"key event used the unplugged kb={removed1}"
      assert p in remaining, f"key event used unknown kb={p}, not in remaining set {remaining}"
    machine.log(f"typed after kbd1 unplug, resolved via kb={new_keys1[-1]}")

    # ── Unplug kbd2 too ───────────────────────────────────────────────
    machine.send_monitor_command("device_del kbd2")
    wait_log(r"^\[compositor\] keyboard gone: kb=0x[0-9a-f]+ \(total=2\)$")
    machine.succeed("pgrep compositor")
    log2 = comp_log()
    gone2 = removed_ptrs(log2)
    assert len(gone2) == 2, f"expected 2 removal lines after both unplugs, got {gone2}"
    removed2 = gone2[1]
    assert removed2 != removed1, "second removal line reported the same pointer as the first"
    assert removed2 in kb_ptrs, f"removed pointer {removed2} was never registered: {kb_ptrs}"
    remaining2 = remaining - {removed2}
    assert remaining2, "no keyboard left to type on after both USB keyboards are gone"
    machine.log(f"kbd2 unplugged (kb={removed2}), compositor alive, remaining={remaining2}")

    before2 = key_event_count()
    machine.send_key("b")
    machine.wait_until_succeeds(f"[ $(grep -cE 'onKeyboardKey' {LOG} || true) -gt {before2} ]", timeout=15)
    new_keys2 = key_ptrs(comp_log())[before2:]
    assert new_keys2, "no key event logged after unplugging both USB keyboards"
    for p in new_keys2:
      assert p not in (removed1, removed2), f"key event used an unplugged kb={p}"
    machine.log(f"typed after both unplugs, resolved via kb={new_keys2[-1]}")

    output = machine.succeed("su - testuser -c '${swcmsg} list-windows'")
    import json
    json.loads(output)
    machine.log("compositor still answers IPC after both unplugs")

    # ── Shutdown with a keyboard already unplugged ──────────────────────
    machine.succeed("systemctl stop compositor.service")
    machine.wait_until_fails("systemctl is-active --quiet compositor.service", timeout=30)
    status = machine.succeed("systemctl show compositor.service -p ExecMainStatus --value").strip()
    assert status == "0", f"compositor exited non-zero after unplug: ExecMainStatus={status}"
    journal = machine.succeed("journalctl -u compositor.service --no-pager")
    assert "dumped" not in journal and "ABRT" not in journal, f"compositor crashed on shutdown after unplug:\n{journal}"
    pstatus, _ = machine.execute("pgrep compositor")
    assert pstatus != 0, "compositor process should have exited"
    machine.log("clean shutdown after unplug: exit 0, no SIGABRT/use-after-free in the journal")
  '';
}
