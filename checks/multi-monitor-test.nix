{ pkgs, compositorPackage, swcmsgPackage, ... }:

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=2
    export COMPOSITOR_AUTOSTART=1
    export COMPOSITOR_TERM="${pkgs.foot}/bin/foot"
    exec ${compositorPackage}/bin/compositor
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

  # A solid magenta toplevel and a pixel count per output, so the test
  # sees what each output shows, not only what swcmsg reports.
  protocols = ../strutlib/resources/scala-native/protocols;
  solidClient = pkgs.runCommandCC "solid-client" {
    nativeBuildInputs = [ pkgs.pkg-config ];
    buildInputs = [ pkgs.wayland ];
  } ''
    mkdir -p $out/bin
    cc -o $out/bin/solid-client ${./solid-client.c} ${protocols}/xdg-shell-protocol.c \
      -I${protocols} $(pkg-config --cflags --libs wayland-client)
  '';

  startSolidClient = pkgs.writeShellScript "start-solid-client" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    ${pkgs.util-linux}/bin/setsid ${solidClient}/bin/solid-client > /tmp/solid-client.out 2>&1 &
  '';

  magentaPixels = pkgs.writeShellScript "magenta-pixels" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils pkgs.gnugrep pkgs.grim ]}
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    ppm=$(mktemp)
    grim -t ppm -o "$1" "$ppm"
    header=$(head -n 3 "$ppm" | wc -c)
    tail -c +$((header + 1)) "$ppm" | od -An -v -tx1 -w3 | grep -c '^ ff 00 ff$' || true
    rm -f "$ppm"
  '';
in
pkgs.testers.runNixOSTest {
  name = "multi-monitor-test";

  nodes.machine = { pkgs, ... }: {
    # No GPU needed — compositor uses headless backend with SWC_HEADLESS_OUTPUTS=2
    virtualisation.qemu.options = [
      "-vga" "none"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      swcmsgPackage
      pkgs.foot
      pkgs.wayland-utils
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
      description = "Scala Compositor (multi-monitor)";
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
        StandardOutput = "journal";
        StandardError = "journal";
        PAMName = "compositor";
        # PAMName opens a logind session, which moves the process into a
        # session scope: `journalctl -u compositor` then sees nothing. Query by
        # identifier instead.
        SyslogIdentifier = "compositor";
        Restart = "on-failure";
        RestartSec = "1";
      };
    };

    systemd.targets.graphical = {
      wantedBy = [ "multi-user.target" ];
    };
  };

  testScript = ''
    import json
    import shlex

    machine.wait_for_unit("multi-user.target")
    machine.sleep(5)

    # ── Verify compositor is running ─────────────────────────────────
    machine.succeed("pgrep compositor")
    machine.succeed("test -S /run/user/1000/wayland-0")
    machine.succeed("test -S /run/user/1000/swc.sock")
    machine.log("Compositor and IPC socket are up")

    # ── Verify two outputs detected ──────────────────────────────────
    output = machine.succeed("su - testuser -c '${swcmsg} list-outputs'")
    machine.log(f"list-outputs: {output}")
    parsed = json.loads(output)
    outputs = parsed.get("outputs", [])
    assert len(outputs) >= 2, f"Expected >= 2 outputs, got {len(outputs)}: {output}"
    machine.log(f"Detected {len(outputs)} outputs: {[o['name'] for o in outputs]}")

    # First output should be focused
    focused = [o for o in outputs if o.get("focused")]
    assert len(focused) == 1, f"Expected exactly 1 focused output, got {len(focused)}"
    machine.log(f"Focused output: {focused[0]['name']}")

    # ── Verify auto-started terminal on focused output ───────────────
    machine.succeed("pgrep foot")
    output = machine.succeed("su - testuser -c '${swcmsg} list-windows'")
    parsed = json.loads(output)
    windows = parsed.get("windows", [])
    mapped = [w for w in windows if w.get("mapped")]
    assert len(mapped) >= 1, f"Expected >= 1 mapped window, got: {output}"
    machine.log(f"Mapped windows: {len(mapped)}")

    # ── Test get-focused-output ──────────────────────────────────────
    output = machine.succeed("su - testuser -c '${swcmsg} get-focused-output'")
    parsed = json.loads(output)
    assert parsed.get("name") is not None, f"Expected focused output name, got: {output}"
    machine.log(f"get-focused-output: {parsed.get('name')}")

    # ── Test workspace switching ─────────────────────────────────────
    # Switch to workspace 2 (should hide the terminal)
    output = machine.succeed("su - testuser -c '${swcmsg} switch-workspace 2'")
    assert '"type":"ok"' in output, f"Expected ok, got: {output}"
    machine.log("Switched to workspace 2")

    # Verify active workspace changed
    output = machine.succeed("su - testuser -c '${swcmsg} list-outputs'")
    parsed = json.loads(output)
    focused_out = [o for o in parsed["outputs"] if o.get("focused")][0]
    assert focused_out["activeWorkspace"] == 2, f"Expected workspace 2, got: {focused_out['activeWorkspace']}"
    machine.log("Workspace 2 is active")

    # Switch back to workspace 1
    machine.succeed("su - testuser -c '${swcmsg} switch-workspace 1'")
    machine.log("Switched back to workspace 1")

    # ── Test focus-output ────────────────────────────────────────────
    # Focus second output (index 1)
    output = machine.succeed("su - testuser -c '${swcmsg} focus-output 1'")
    assert '"type":"ok"' in output, f"Expected ok, got: {output}"

    output = machine.succeed("su - testuser -c '${swcmsg} get-focused-output'")
    parsed = json.loads(output)
    machine.log(f"After focus-output 1: focused = {parsed.get('name')}")

    # Focus back to first output (index 0)
    machine.succeed("su - testuser -c '${swcmsg} focus-output 0'")
    machine.log("Focused back to output 0")

    # ── Test move-to-workspace ───────────────────────────────────────
    # Move the terminal to workspace 3
    output = machine.succeed("su - testuser -c '${swcmsg} move-to-workspace 3'")
    assert '"type":"ok"' in output, f"Expected ok, got: {output}"
    machine.log("Moved window to workspace 3")

    # Switch to workspace 3 to verify the window is there
    machine.succeed("su - testuser -c '${swcmsg} switch-workspace 3'")
    output = machine.succeed("su - testuser -c '${swcmsg} list-windows'")
    parsed = json.loads(output)
    mapped = [w for w in parsed.get("windows", []) if w.get("mapped")]
    assert len(mapped) >= 1, f"Expected window on workspace 3, got: {output}"
    machine.log("Window found on workspace 3")

    # ── Each output shows its own layout region ──────────────────────
    # A client on output 2's workspace must be on HEADLESS-2's pixels and not
    # on HEADLESS-1's. With every scene output stuck at (0,0) it was on neither.
    machine.succeed("su - testuser -c '${swcmsg} focus-output 1'")
    machine.succeed("su - testuser -c '${startSolidClient}'")
    machine.wait_until_succeeds("grep -q '^MAPPED' /tmp/solid-client.out", timeout=15)
    machine.sleep(1)
    on_1 = int(machine.succeed("su - testuser -c '${magentaPixels} HEADLESS-1'").strip())
    on_2 = int(machine.succeed("su - testuser -c '${magentaPixels} HEADLESS-2'").strip())
    machine.log(f"client pixels: HEADLESS-1={on_1} HEADLESS-2={on_2}")
    assert on_2 > 0, "HEADLESS-2 does not show the client on its workspace"
    assert on_1 == 0, "HEADLESS-1 shows the client of HEADLESS-2's workspace"

    # ── Every output commit is logged ────────────────────────────────
    # The compositor's stderr goes to the journal. The screen-on (wake) commit
    # is not exercised: only real input wakes the screen, and the headless
    # backend has no input devices, so machine.send_key() never reaches swc.
    def commit_lines(pattern):
        out = machine.succeed("journalctl -t compositor -o cat --no-pager")
        return [l for l in out.splitlines() if pattern in l]

    up = commit_lines("commit enabled=1 mode=- -> ok")
    assert len(up) == 2, f"Expected 2 bring-up commit lines, got: {up}"
    assert not commit_lines("FAILED"), "Unexpected FAILED commit line"
    machine.log(f"Bring-up commits: {up}")

    # ── A reload applies outputs.<name>.scale, names a changed mirror ──
    # `list-outputs` reports the effective size (output-content-test case 6).
    def list_outputs():
        return json.loads(machine.succeed("su - testuser -c '${swcmsg} list-outputs'"))["outputs"]

    def headless2_size():
        o = next(o for o in list_outputs() if o["name"] == "HEADLESS-2")
        return (o["width"], o["height"])

    def reload_with(outputs):
        text = json.dumps({"outputs": outputs})
        machine.succeed(f"mkdir -p /etc/swc && echo {shlex.quote(text)} > /etc/swc/config.json")
        reply = machine.succeed("su - testuser -c '${swcmsg} reload-config'")
        assert '"type":"ok"' in reply, f"Expected ok, got: {reply}"

    # The file applied, an item did not: rc 1, the item named, the file not refused.
    def reload_not_applied(config, item):
        text = json.dumps(config)
        machine.succeed(f"mkdir -p /etc/swc && echo {shlex.quote(text)} > /etc/swc/config.json")
        rc, reply = machine.execute("su - testuser -c '${swcmsg} reload-config'")
        machine.log(f"reload-config rc {rc}: {reply}")
        assert rc == 1, f"Expected rc 1, got {rc}: {reply}"
        assert f"applied; not applied: {item}" in reply, reply
        assert "running configuration kept" not in reply, reply
        machine.succeed("systemctl is-active --quiet compositor")
        return reply

    def wait_lines(pattern, count):
        machine.wait_until_succeeds(
            f"test $(journalctl -t compositor -o cat --no-pager | grep -cF {shlex.quote(pattern)}) -eq {count}",
            timeout=15)

    COMMIT = "output HEADLESS-2 commit"
    UNCHANGED = "output HEADLESS-2 mode, transform and scale unchanged"
    MIRROR = "[compositor] config: output HEADLESS-2 mirror changed; restart swc to apply"

    width, height = headless2_size()
    commits = len(commit_lines(COMMIT))

    # Scale only: one commit, no mode, the effective size halves.
    reload_with({"HEADLESS-2": {"scale": 2.0}})
    wait_lines(COMMIT, commits + 1)
    assert "commit enabled=1 mode=- -> ok" in commit_lines(COMMIT)[-1], commit_lines(COMMIT)[-1]
    assert headless2_size() == (width // 2, height // 2), f"scale 2.0: {headless2_size()}"

    # The same file again: no commit.
    reload_with({"HEADLESS-2": {"scale": 2.0}})
    wait_lines(UNCHANGED, 1)
    assert len(commit_lines(COMMIT)) == commits + 1, commit_lines(COMMIT)
    assert headless2_size() == (width // 2, height // 2), f"scale 2.0 again: {headless2_size()}"

    # Entry dropped: the scale is undone.
    reload_with({})
    wait_lines(COMMIT, commits + 2)
    assert headless2_size() == (width, height), f"entry dropped: {headless2_size()}"

    # Dropped at 1.0: no commit.
    reload_with({})
    wait_lines(UNCHANGED, 2)
    assert len(commit_lines(COMMIT)) == commits + 2, commit_lines(COMMIT)

    # A mirror added: the restart line, rc 1 naming it, the outputs do not move.
    before = list_outputs()
    reload_not_applied({"outputs": {"HEADLESS-2": {"mirror": "HEADLESS-1"}}}, "output HEADLESS-2 mirror (restart swc)")
    wait_lines(MIRROR, 1)
    assert list_outputs() == before, f"mirror added: {list_outputs()} != {before}"
    assert len(commit_lines(COMMIT)) == commits + 2, commit_lines(COMMIT)
    assert not commit_lines("FAILED"), "Unexpected FAILED commit line"
    machine.log(f"Reload scale: {commit_lines(COMMIT)}; {commit_lines(MIRROR)}")

    # ── A mode the connector does not offer, every other key applied ──
    def headless1_size():
        o = next(o for o in list_outputs() if o["name"] == "HEADLESS-1")
        return (o["width"], o["height"])

    width1, height1 = headless1_size()
    # Both headless outputs have a gamma LUT size of 0, so the same
    # reload's `gamma` change reaches neither — two more not-applied items,
    # after the mode item; the mode item is still first (reload_not_applied's rule).
    reply = reload_not_applied(
        {"outputs": {"HEADLESS-1": {"mode": "1234x567@60", "scale": 2.0}, "HEADLESS-2": {"scale": 2.0}},
         "gamma": 0.5,
         "screenCycleOffSeconds": 9},
        "output HEADLESS-1 mode 1234x567@60 not offered")
    assert "output HEADLESS-1 gamma" in reply, reply
    assert "output HEADLESS-2 gamma" in reply, reply
    wait_lines("output HEADLESS-1: mode 1234x567@60 not offered, using the preferred mode", 1)
    assert headless1_size() == (width1 // 2, height1 // 2), f"scale beside the mode: {headless1_size()}"
    assert headless2_size() == (width // 2, height // 2), f"the other output: {headless2_size()}"
    wait_lines("reload-config: gamma 1.0 → 0.5", 1)
    wait_lines("off 9 s", 1)
    assert not commit_lines("FAILED"), "Unexpected FAILED commit line"

    # The file without the mode: ok again, and the keys are undone.
    reload_with({})
    assert headless1_size() == (width1, height1), f"entry dropped: {headless1_size()}"
    assert headless2_size() == (width, height), f"entry dropped: {headless2_size()}"

    # ── A reload while off applies on the power-on, no second reload ──
    OFF_COMMIT = "commit enabled=0 mode=- -> ok"

    def solid_width():
        windows = json.loads(machine.succeed("su - testuser -c '${swcmsg} list-windows'"))["windows"]
        g = next(w for w in windows if w["title"] == "solid-client")["geometry"]
        return g.get("w", g.get("width"))

    reload_with({})
    assert headless2_size() == (width, height), f"before the cycle: {headless2_size()}"
    tiled = solid_width()
    assert tiled > width // 2, f"solid-client before the cycle: {tiled}"
    offs = len(commit_lines(OFF_COMMIT))

    machine.succeed("su - testuser -c '${swcmsg} screen-cycle 6'")
    wait_lines(OFF_COMMIT, offs + 2)
    reload_with({"HEADLESS-2": {"scale": 2}})
    wait_lines("output HEADLESS-2 is off", 1)
    machine.log(f"Reload while off: {commit_lines('is off')}")
    assert headless2_size() == (width, height), f"scale applied while off: {headless2_size()}"

    wait_lines("screen cycle: on 2 outputs", 1)
    machine.log(f"After the on commit: {list_outputs()}; solid-client width {solid_width()}")
    assert headless2_size() == (width // 2, height // 2), f"after the on commit: {headless2_size()}"
    assert solid_width() <= width // 2, f"solid-client not retiled: {solid_width()} on {width // 2}"
    assert not commit_lines("FAILED"), "Unexpected FAILED commit line"

    reload_with({})
    assert headless2_size() == (width, height), f"entry dropped after the cycle: {headless2_size()}"

    offs = len(commit_lines(OFF_COMMIT))
    machine.succeed("su - testuser -c '${swcmsg} set-screen-off-timeout 1'")
    wait_lines(OFF_COMMIT, offs + 2)
    machine.log(f"Screen-off commits: {commit_lines('commit enabled=0')}")
    machine.succeed("su - testuser -c '${swcmsg} set-screen-off-timeout 0'")

    # ── Cleanup ──────────────────────────────────────────────────────
    machine.succeed("su - testuser -c '${swcmsg} exit'")
    machine.sleep(2)
    status, _ = machine.execute("pgrep compositor")
    assert status != 0, "Compositor should have exited"
    machine.log("All multi-monitor tests passed!")
  '';
}
