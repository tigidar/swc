{ pkgs, compositorPackage, swcmsgPackage, agentuiPackage, agentuiModule, ... }:

# nixosModules.agentui with the packaged agentica-ui. Checks: the
# launcher fragment starts the unit once the compositor's socket exists; ui.pid
# 0600 equals the unit's MainPID; `agent: hidden` by the ui.pid claim; Super+A →
# `shown`; `kill -9` → back within 2 s with a new pid in ui.pid, Super+A works
# again; `systemd-analyze --user security` <= 4.0; /etc/swc/agentui.json carries
# the settings and the admin lock; five crashes in 10 s → start-limit-hit, unit
# down, Super+A shows the overlay's "not enabled" line; a lock leaves the
# sidecar's pid alone; `swcmsg exit` ends the sidecar. Inside the
# unit's namespaces `swcmsg spawn` and `--socket swc-ctl.sock` cannot connect,
# and the runtime dir holds wayland-0 and agentica only.

let
  uiPid = "/run/user/1000/agentica/ui.pid";

  # Every user-side command: the testuser's runtime dir, display and manager.
  asUser = pkgs.writeShellScript "as-user" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    export PATH=${pkgs.lib.makeBinPath [ pkgs.systemd pkgs.coreutils pkgs.util-linux swcmsgPackage pkgs.swaylock ]}:$PATH
    exec "$@"
  '';

  # Run "$2…" inside unit $1's user and mount namespaces (its
  # MainPID), as the testuser, who owns the unit's private user namespace;
  # `--preserve-credentials` keeps uid 1000, which SO_PEERCRED then shows.
  # Prints the command's output and a last `rc=<n>` line.
  inUnit = pkgs.writeShellScript "in-unit" ''
    pid=$(systemctl --user show "$1" -p MainPID --value)
    shift
    [ -n "$pid" ] && [ "$pid" != 0 ] || { echo "in-unit: no MainPID"; echo rc=2; exit 0; }
    nsenter -t "$pid" -U -m --preserve-credentials -- ${pkgs.bash}/bin/bash -c "$*" 2>&1
    echo "rc=$?"
  '';

  startSwaylock = pkgs.writeShellScript "start-swaylock" ''
    setsid swaylock --color 000000 > /tmp/swaylock.out 2>&1 < /dev/null &
  '';

  # Pixels of colour $1 ("rr gg bb") on the whole screen.
  colourPixels = pkgs.writeShellScript "colour-pixels" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils pkgs.gnugrep pkgs.grim ]}
    ppm=$(mktemp)
    grim -t ppm "$ppm"
    header=$(head -n 3 "$ppm" | wc -c)
    tail -c +$((header + 1)) "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $1$" || true
    rm -f "$ppm"
  '';
in
pkgs.testers.runNixOSTest {
  name = "agentui-unit-vm-test";

  nodes.machine = { config, pkgs, lib, ... }: {
    imports = [ agentuiModule ];

    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    modules.swc.agentui = {
      enable = true;
      package = agentuiPackage;
      user = "testuser";
      settings.sidebarColumns = 24;
      overridable = lib.mkForce [ "font" ];
    };

    environment.systemPackages = [ compositorPackage swcmsgPackage pkgs.procps ];

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
    };

    security.pam.services.compositor.startSession = true;
    security.pam.services.swaylock = { };

    systemd.services.compositor = {
      description = "Scala Compositor";
      wantedBy = [ "multi-user.target" ];
      after = [ "systemd-user-sessions.service" ];
      conflicts = [ "getty@tty1.service" ];

      serviceConfig = {
        ExecStart = pkgs.writeShellScript "start-compositor" ''
          export XDG_RUNTIME_DIR=/run/user/1000
          export WLR_RENDERER=pixman
          export WLR_LOG=error
          ${config.modules.swc.agentui.sessionStart}
          exec ${compositorPackage}/bin/compositor
        '';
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
    import json, re, time

    def user(cmd):
        return machine.succeed(f"su testuser -s /bin/sh -c {json.dumps('${asUser} ' + cmd)}")

    def wait_agent(state, timeout=20):
        machine.wait_until_succeeds(
            f"su testuser -s /bin/sh -c '${asUser} swcmsg get-status' | grep -qF '\"agent\":\"{state}\"'",
            timeout=timeout)

    def assert_agent(state):
        out = user("swcmsg get-status")
        assert f'"agent":"{state}"' in out, out

    def pixels(colour):
        return int(user(f"${colourPixels} '{colour}'").strip())

    def wait_pixels(colour):
        count = json.dumps("${asUser} ${colourPixels} " + repr(colour))
        machine.wait_until_succeeds(f"test $(su testuser -s /bin/sh -c {count}) -gt 0", timeout=20)

    def main_pid():
        return user("systemctl --user show -p MainPID --value agentica-ui").strip()

    def sidecar_pid():
        return machine.succeed("cat ${uiPid}").strip()

    # ── up at session start, nobody starts it by hand ──────────────────
    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=60)
    machine.wait_until_succeeds("test -e ${uiPid}", timeout=30)
    wait_agent("hidden")
    assert sidecar_pid() == main_pid(), (sidecar_pid(), main_pid())
    assert machine.succeed("stat -c %a ${uiPid}").strip() == "600"
    assert machine.succeed("stat -c %a /run/user/1000/agentica").strip() == "700"
    # ── No tier socket in the unit's namespace ─────────────────────────
    # Design ipc-authorization §Threat model, Option C: wayland-0 and
    # %t/agentica only.
    def in_unit(cmd):
        out = user(f"${inUnit} agentica-ui '{cmd}'")
        print(f"[agentica-ui] {cmd}\n{out}")
        return out

    for cmd in ["swcmsg spawn touch /home/testuser/escaped",
                "swcmsg --socket swc-ctl.sock switch-workspace 2"]:
        out = in_unit(cmd)
        assert "rc=1" in out and ("cannot connect" in out or "No such file" in out), out
    out = in_unit("ls -A /run/user/1000")
    assert "rc=0" in out and "wayland-0" in out and "agentica" in out, out
    for sock in ["swc.sock", "swc-ctl.sock", "swc-ro.sock"]:
        assert sock not in out, (sock, out)
    machine.sleep(2)
    machine.fail("test -e /home/testuser/escaped")

    show = user("systemctl --user show agentica-ui -p Restart -p RestartUSec -p StartLimitBurst -p StartLimitIntervalUSec")
    print(show)
    assert "Restart=on-failure" in show and "RestartUSec=1s" in show, show
    assert "StartLimitBurst=5" in show and "StartLimitIntervalUSec=10s" in show, show

    # ── /etc/swc/agentui.json: defaults + the admin's allowlist ────────
    policy = json.loads(machine.succeed("cat /etc/swc/agentui.json"))
    print(policy)
    assert policy["overridable"] == ["font"], policy
    assert policy["defaults"] == {
        "font": "16x32", "sidebarColumns": 24, "wipeOnLock": True, "transcriptLines": 2000}, policy

    # ── systemd-analyze --user security <= 4.0 ─────────────────────────
    table = user("systemd-analyze --user security --no-pager agentica-ui.service || true")
    print(table)
    m = re.search(r"Overall exposure level for \S+: ([0-9.]+)", table)
    assert m and float(m.group(1)) <= 4.0, m and m.group(1)

    # ── Super+A swaps it in and out ────────────────────────────────────
    machine.send_key("meta_l-a")
    wait_agent("shown")
    machine.send_key("meta_l-a")
    wait_agent("hidden")

    # ── kill -9: back within 2 s, ui.pid rewritten, Super+A again ──────
    first = sidecar_pid()
    # Timed inside the guest: the driver's wait_until_succeeds polls once a second.
    ms = int(machine.succeed(
        f"t0=$(date +%s%N); kill -9 {first}; "
        f"until [ -s ${uiPid} ] && [ \"$(cat ${uiPid})\" != {first} ]; do "
        f"[ $(( ($(date +%s%N) - t0) / 1000000 )) -lt 5000 ] || exit 1; sleep 0.02; done; "
        f"echo $(( ($(date +%s%N) - t0) / 1000000 ))").strip())
    print(f"sidecar back in {ms} ms")
    assert ms < 2000, ms
    second = sidecar_pid()
    machine.wait_until_succeeds(
        f"test \"$(su testuser -s /bin/sh -c '${asUser} systemctl --user show -p MainPID --value agentica-ui')\" = {second}",
        timeout=5)
    wait_agent("hidden")
    machine.send_key("meta_l-a")
    wait_agent("shown")
    machine.send_key("meta_l-a")
    wait_agent("hidden")

    # ── five crashes in 10 s: the unit stays down, the overlay's line ──
    user("systemctl --user reset-failed agentica-ui")
    for crash in range(8):
        # RestartSec=1 lands 1.03-1.24 s after a kill here (measured), so
        # the 1.2 s sleep can end in the gap: wait up to 1 s more for the new
        # pid, unless the start limit already stopped the unit.
        pid = main_pid()
        for _ in range(10):
            if pid != "0" or user("systemctl --user show -p Result --value agentica-ui").strip() == "start-limit-hit":
                break
            time.sleep(0.1)
            pid = main_pid()
        if pid == "0":
            break
        machine.succeed(f"kill -9 {pid} || true")
        time.sleep(1.2)
    machine.wait_until_succeeds(
        "su testuser -s /bin/sh -c '${asUser} systemctl --user show -p Result --value agentica-ui' | grep -qx start-limit-hit",
        timeout=15)
    assert user("systemctl --user is-active agentica-ui || true").strip() == "failed"
    wait_agent("absent")
    assert pixels("e0 80 80") == 0
    machine.send_key("meta_l-a")
    wait_pixels("e0 80 80")
    machine.send_key("esc")

    # ── the next session's start is not refused; exit ends the sidecar ─
    user("systemctl --user reset-failed agentica-ui")
    user("systemctl --user start agentica-ui")
    wait_agent("hidden")

    # ── a lock is nothing to the unit (last: a killed locker stays locked) ─
    third = main_pid()
    user("${startSwaylock}")
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qF 'session lock: locked'", timeout=20)
    machine.sleep(2)
    assert main_pid() == third, (main_pid(), third)

    user("swcmsg exit || true")
    machine.wait_until_fails("pgrep -x compositor", timeout=30)
    # The unit's final state, not a pgrep that can land in a RestartSec gap. An
    # empty answer: the user manager has gone with the session.
    machine.wait_until_succeeds(
        "s=$(su testuser -s /bin/sh -c '${asUser} systemctl --user show -p SubState --value agentica-ui' 2>/dev/null || true); "
        "[ \"$s\" = dead ] || [ \"$s\" = failed ] || [ -z \"$s\" ]", timeout=30)
    machine.fail("pgrep -x agentica-ui")
  '';
}
