{ pkgs, compositorPackage, swcmsgPackage, ... }:

# Server-side decorations, full compositor in a VM (headless
# output, pixman, real clients over the real socket).
#
# Run 1, `decorations: on` from overrides.json over a system file that says
# `off` (the key is user-overridable): the zxdg_decoration_manager_v1 global
# is in the registry; a client asking server_side and one asking client_side
# both get server_side (the second with an "overridden" log line); the bar's
# pixels are on screen and the client is configured below it; a press on the
# title moves the window (bar drag), a window killed mid-drag and one gone
# mid-mode-negotiation leave swc running; a press on the close button sends
# xdg_toplevel.close; reload-config with `off` answers alpha client_side
# (bar gone, geometry grows by the bar) and `on` again re-decides it
# server_side; a session lock shows no bar.
# In run 1: a window rule `{"appIdPattern":"^csd-app$",
# "decorations":"client"}` answers `csd-app` client_side (no bar, the focus
# border instead); an app id set to csd-app after the initial commit
# re-decides once (server_side → client_side, bar destroyed); another app id
# keeps server_side and its bar.
# Run 2, `decorations: off`: the global is absent, no bar pixels; the same
# rule is ignored with one log line.
# Run 3, continuing run 2: reload-config with `on` creates the
# global (zeta, which never bound it, keeps no bar); a client mapped after
# it gets a bar; reload-config with `off` drops it, the window's geometry
# grows by the bar, and a later client is answered client_side.

let
  overridesPath = "/tmp/swc-overrides.json";

  systemConfig = pkgs.writeText "swc-config.json" (builtins.toJSON {
    decorations = "off";
  });
  csdRule = [ { appIdPattern = "^csd-app$"; decorations = "client"; } ];
  overridesOn = pkgs.writeText "overrides-on.json" (builtins.toJSON {
    decorations = "on";
    windowRules = csdRule;
  });
  overridesOff = pkgs.writeText "overrides-off.json" (builtins.toJSON {
    decorations = "off";
    windowRules = csdRule;
  });

  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=1
    export SWC_VIRTUAL_INPUT=1
    export SWC_OVERRIDES=${overridesPath}
    exec ${compositorPackage}/bin/compositor
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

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

  # Run a deco-client as testuser in the background, output to /tmp/<name>.out.
  startClient = pkgs.writeShellScript "start-deco-client" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    name="$1"; shift
    ${pkgs.util-linux}/bin/setsid ${decoClient}/bin/deco-client "$@" > /tmp/$name.out 2>&1 &
    echo $! > /tmp/$name.pid
  '';

  decoClientFg = pkgs.writeShellScript "deco-client-fg" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    exec ${decoClient}/bin/deco-client "$@"
  '';

  # Pixels of one RGB colour (hex triplet "rr gg bb") on HEADLESS-1.
  countPixels = pkgs.writeShellScript "count-pixels" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils pkgs.gnugrep pkgs.grim ]}
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    ppm=$(mktemp)
    grim -t ppm -o HEADLESS-1 "$ppm"
    header=$(head -n 3 "$ppm" | wc -c)
    tail -c +$((header + 1)) "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $1\$" || true
    rm -f "$ppm"
  '';

  startSwaylock = pkgs.writeShellScript "start-swaylock" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    ${pkgs.util-linux}/bin/setsid ${pkgs.swaylock}/bin/swaylock --color 000000 > /tmp/swaylock.out 2>&1 &
  '';
in
pkgs.testers.runNixOSTest {
  name = "decorations-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [ "-vga" "none" ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [ compositorPackage swcmsgPackage ];
    environment.etc."swc/config.json".source = systemConfig;

    fonts.packages = [ pkgs.dejavu_fonts ];

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
    };

    systemd.tmpfiles.rules = [ "d /run/user/1000 0700 testuser testuser -" ];

    security.pam.services.compositor.startSession = true;
    security.pam.services.swaylock = { };

    # Not wanted by any target: the test script writes overrides.json first.
    systemd.services.compositor = {
      description = "Scala Compositor (decorations)";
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
    import json

    BAR = 34            # core.windows.Decoration.BarHeight
    BAR_BG = "2b 30 3b" # Decoration.Background
    BAR_SHADED = "1e 22 29" # FocusCue.shade(Background, 30): an unfocused window's bar
    MAGENTA = "ff 00 ff"
    BORDER = "4c 9f d9" # FocusCue.BorderColour

    def as_user(cmd):
        return machine.succeed(f"su - testuser -c {json.dumps(cmd)}")

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    def wait_log(needle, timeout=15):
        machine.wait_until_succeeds(
            f"journalctl -t compositor --no-pager -o cat | grep -F -- {json.dumps(needle)}", timeout=timeout)

    def pixels(colour):
        return int(as_user(f"${countPixels} '{colour}'").strip())

    def bar_pixels():
        return pixels(BAR_BG) + pixels(BAR_SHADED)

    def wait_bar_pixels(op, n, timeout=10):
        machine.wait_until_succeeds(
            f"test $(( $(su - testuser -c \"${countPixels} '{BAR_BG}'\") + $(su - testuser -c \"${countPixels} '{BAR_SHADED}'\") )) {op} {n}",
            timeout=timeout)

    def client(name, *args):
        as_user("${startClient} " + name + " " + " ".join(str(a) for a in args))

    def out(name):
        return machine.succeed(f"cat /tmp/{name}.out")

    def wait_out(name, needle, timeout=15):
        try:
            machine.wait_until_succeeds(f"grep -qF -- {json.dumps(needle)} /tmp/{name}.out", timeout=timeout)
        except Exception:
            machine.log("/tmp/" + name + ".out: " + machine.execute(f"cat /tmp/{name}.out")[1])
            machine.log("swc log tail: " + machine.execute("journalctl -t compositor --no-pager -o cat | tail -20")[1])
            machine.log("processes: " + machine.execute("ps -eo pid,stat,wchan:20,args | grep -E 'deco|compositor'")[1])
            raise

    def windows():
        return json.loads(as_user("${swcmsg} list-windows")).get("windows", [])

    def geometry(title):
        for w in windows():
            if w.get("title") == title and w.get("geometry"):
                g = w["geometry"]
                return (g["x"], g["y"], g.get("w", g.get("width")), g.get("h", g.get("height")))
        return None

    def ptr(*args):
        as_user("${decoClientFg} ptr " + " ".join(str(a) for a in args))

    def alive():
        machine.succeed("pgrep -x compositor || pgrep -f bin/compositor")
        as_user("${swcmsg} get-focused")

    def start(overrides):
        machine.succeed(f"install -m 0644 -o testuser -g users {overrides} ${overridesPath}")
        machine.succeed("systemctl start compositor")
        machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
        machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=30)

    machine.wait_for_unit("multi-user.target")

    # ══ Run 1: decorations on (overrides.json over a system "off") ═════
    start("${overridesOn}")
    wait_log("config: decorations on")
    r = as_user("${decoClientFg} registry")
    assert "DECO_GLOBAL yes" in r, r

    # ── server_side asked → server_side; configured below the bar ─────
    client("alpha", "window", "alpha", "server")
    wait_out("alpha", "MAPPED")
    wait_out("alpha", "DECO_CONFIGURE 2")
    machine.wait_until_succeeds("grep -q '^CONFIGURE 1920x' /tmp/alpha.out", timeout=10)
    first = [l for l in out("alpha").splitlines() if l.startswith("CONFIGURE ")]
    assert any(l == f"CONFIGURE 1920x{1080 - BAR}" for l in first), first
    machine.wait_until_succeeds(f"test \"$(su - testuser -c \"${countPixels} '{BAR_BG}'\")\" -gt 1000", timeout=10)
    assert pixels(MAGENTA) > 0
    g = geometry("alpha")
    assert g is not None and g[1] == BAR, g
    machine.log(f"alpha geometry {g}, bar pixels {pixels(BAR_BG)}")

    # ── client_side asked → overridden, still server_side ─────────────
    client("beta", "window", "beta", "client")
    wait_out("beta", "DECO_CONFIGURE 2")
    wait_out("beta", "MAPPED")
    wait_log("requested client_side; overridden: server_side")

    # ── a client that never binds the protocol keeps CSD: no bar ──────
    client("gamma", "window", "gamma", "nobind")
    wait_out("gamma", "MAPPED")
    machine.sleep(1)
    assert "DECO_CONFIGURE" not in out("gamma"), out("gamma")

    # ── no preference ("none") → the compositor's answer: server_side ─
    client("iota", "window", "iota", "none")
    wait_out("iota", "DECO_CONFIGURE 2")
    machine.succeed("kill $(cat /tmp/iota.pid)")

    # ── reload-config with off drops the bars, on brings them back
    before = geometry("alpha")
    machine.succeed("install -m 0644 -o testuser -g users ${overridesOff} ${overridesPath}")
    as_user("${swcmsg} reload-config")
    wait_log("config: decorations off (reload-config)")
    wait_log("reload-config: client_side (was server_side)")
    machine.wait_until_succeeds("test \"$(grep -c '^DECO_CONFIGURE' /tmp/alpha.out)\" -ge 2", timeout=10)
    assert [l for l in out("alpha").splitlines() if l.startswith("DECO_CONFIGURE")][-1] == "DECO_CONFIGURE 1", out("alpha")
    wait_bar_pixels("-eq", 0)
    after = geometry("alpha")
    assert after[1] == before[1] - BAR and after[3] == before[3] + BAR, (before, after)
    machine.log(f"reload off: alpha {before} -> {after}")
    alive()
    # Back on: the global is kept, every decoration re-decided by rule.
    machine.succeed("install -m 0644 -o testuser -g users ${overridesOn} ${overridesPath}")
    as_user("${swcmsg} reload-config")
    wait_log("config: decorations on (reload-config): zxdg_decoration_manager_v1 kept")
    wait_bar_pixels("-gt", 1000)
    assert [l for l in out("alpha").splitlines() if l.startswith("DECO_CONFIGURE")][-1] == "DECO_CONFIGURE 2", out("alpha")
    machine.wait_until_succeeds(f"su - testuser -c '${swcmsg} list-windows' | grep -q '\"y\":{BAR}'", timeout=10)
    assert geometry("alpha") == before, (before, geometry("alpha"))

    # ── close button: xdg_toplevel.close, the client decides ──────────
    machine.succeed("kill $(cat /tmp/gamma.pid)")
    machine.succeed("kill $(cat /tmp/beta.pid)")
    machine.wait_until_succeeds("test \"$(su - testuser -c '${swcmsg} list-windows' | grep -o '\"mapped\":true' | wc -l)\" = 1", timeout=10)
    g = geometry("alpha")
    x, y, w, h = g
    ptr("abs", x + w - 17, y - 17, "press", "release")
    wait_out("alpha", "CLOSE")
    machine.wait_until_succeeds("test \"$(su - testuser -c '${swcmsg} list-windows' | grep -o '\"mapped\":true' | wc -l)\" = 0", timeout=10)
    alive()

    # ── title drag moves the window; killed mid-drag, swc lives ───────
    client("delta", "window", "delta", "server")
    wait_out("delta", "MAPPED")
    machine.wait_until_succeeds("grep -q 'DECO_CONFIGURE 2' /tmp/delta.out", timeout=10)
    machine.sleep(1)
    x, y, w, h = geometry("delta")
    # One pointer device holds the button for 6 s; the window is killed while it is down.
    client("drag", "ptr", "abs", x + 200, y - 17, "press", "abs", x + 300, y + 83,
           "sleep", 6000, "abs", x + 400, y + 183, "release")
    wait_out("drag", "PTR abs")
    machine.wait_until_succeeds("test \"$(grep -c '^PTR' /tmp/drag.out)\" -ge 3", timeout=10)
    machine.wait_until_succeeds(
        f"su - testuser -c '${swcmsg} list-windows' | grep -q '\"x\":{x + 100}'", timeout=10)
    moved = geometry("delta")
    assert moved[0] == x + 100 and moved[1] == y + 100, ((x, y, w, h), moved)
    machine.succeed("kill -9 $(cat /tmp/delta.pid)")
    wait_out("drag", "PTR release", timeout=15)
    alive()

    # ── gone mid-mode-negotiation, ten times: swc lives ───────────────
    for i in range(10):
        r = as_user(f"${decoClientFg} window early{i} server --exit-early")
        assert "EXIT_EARLY" in r, r
    machine.sleep(1)
    alive()
    assert "decorations: window" in swc_log()

    # ── Per-app decoration mode from a window rule ────────────────────
    machine.wait_until_succeeds("test \"$(su - testuser -c '${swcmsg} list-windows' | grep -o '\"mapped\":true' | wc -l)\" = 0", timeout=10)
    # csd-app asks server_side; the rule answers client_side: no bar, the focus border.
    client("csd", "window", "csd", "server", "--app-id", "csd-app")
    wait_out("csd", "MAPPED")
    wait_out("csd", "DECO_CONFIGURE 1")
    machine.sleep(1)
    assert "DECO_CONFIGURE 2" not in out("csd"), out("csd")
    machine.wait_until_succeeds(f"test \"$(su - testuser -c \"${countPixels} '{BORDER}'\")\" -gt 0", timeout=10)
    assert pixels(BAR_BG) == 0, "a bar on a client_side window"
    g = geometry("csd")
    assert g is not None and g[1] == 0, g
    machine.log(f"csd: {out('csd').splitlines()}, geometry {g}, border pixels {pixels(BORDER)}")

    # app id set after the initial commit: server_side, then re-decided once to client_side.
    client("late", "window", "late", "none", "--app-id", "late-app", "--late-app-id", "csd-app")
    wait_out("late", "APP_ID csd-app")
    wait_out("late", "DECO_CONFIGURE 1")
    lines = out("late").splitlines()
    decos = [l for l in lines if l.startswith("DECO_CONFIGURE")]
    assert decos[0] == "DECO_CONFIGURE 2" and decos[-1] == "DECO_CONFIGURE 1", lines
    wait_log("app id set after the initial commit: client_side (was server_side)")
    machine.sleep(1)
    assert pixels(BAR_BG) == 0, "the late window kept its bar"
    machine.log(f"late: {out('late').splitlines()}")

    # Another app id: server_side and its bar.
    client("other", "window", "other", "client", "--app-id", "other-app")
    wait_out("other", "MAPPED")
    wait_out("other", "DECO_CONFIGURE 2")
    machine.wait_until_succeeds(f"test \"$(su - testuser -c \"${countPixels} '{BAR_BG}'\")\" -gt 1000", timeout=10)
    assert "DECO_CONFIGURE 1" not in out("other"), out("other")
    machine.log(f"other: {out('other').splitlines()}, bar pixels {pixels(BAR_BG)}")
    for n in ("csd", "late", "other"):
        machine.succeed(f"kill $(cat /tmp/{n}.pid)")
    machine.wait_until_succeeds("test \"$(su - testuser -c '${swcmsg} list-windows' | grep -o '\"mapped\":true' | wc -l)\" = 0", timeout=10)

    # ── session lock: the locked screen shows no bar ──────────────────
    client("eps", "window", "secret-title", "server")
    wait_out("eps", "MAPPED")
    machine.wait_until_succeeds(f"test \"$(su - testuser -c \"${countPixels} '{BAR_BG}'\")\" -gt 1000", timeout=10)
    as_user("${startSwaylock}")
    wait_log("session lock: locked", timeout=20)
    machine.sleep(1)
    assert pixels(BAR_BG) == 0, "bar visible on the locked screen"
    assert pixels(MAGENTA) == 0, "window visible on the locked screen"

    log1 = swc_log()
    machine.succeed("systemctl stop compositor")
    machine.succeed("pkill -9 swaylock || true; pkill -9 deco-client || true")

    # ══ Run 2: decorations off — the global is absent, no bar ══════════
    machine.succeed("journalctl --rotate; journalctl --vacuum-time=1s")
    start("${overridesOff}")
    wait_log("config: decorations off")
    wait_log("config: decorations off; 1 windowRules decorations field(s) ignored")
    r = as_user("${decoClientFg} registry")
    assert "DECO_GLOBAL no" in r, r
    client("zeta", "window", "zeta", "server")
    wait_out("zeta", "MAPPED")
    wait_out("zeta", "DECO_ABSENT")
    machine.wait_until_succeeds("grep -q '^CONFIGURE 1920x1080' /tmp/zeta.out", timeout=10)
    machine.sleep(1)
    assert pixels(MAGENTA) > 0
    assert pixels(BAR_BG) == 0, "a bar with decorations off"

    # ══ Run 3: boot off, reload on, reload off ═════════════════════════
    # zeta (DECO_ABSENT) is still mapped from run 2.
    machine.succeed("install -m 0644 -o testuser -g users ${overridesOn} ${overridesPath}")
    as_user("${swcmsg} reload-config")
    wait_log("config: decorations on (reload-config): zxdg_decoration_manager_v1 created")
    r = as_user("${decoClientFg} registry")
    assert "DECO_GLOBAL yes" in r, r
    machine.sleep(1)
    assert bar_pixels() == 0, "a bar on a window that never bound the global"
    client("eta", "window", "eta", "server")
    wait_out("eta", "MAPPED")
    wait_out("eta", "DECO_CONFIGURE 2")
    wait_bar_pixels("-gt", 1000)
    machine.wait_until_succeeds(f"su - testuser -c '${swcmsg} list-windows' | grep -q '\"y\":{BAR}'", timeout=10)
    before = geometry("eta")
    assert before is not None and before[1] == BAR, before
    machine.succeed("install -m 0644 -o testuser -g users ${overridesOff} ${overridesPath}")
    as_user("${swcmsg} reload-config")
    wait_log("config: decorations off (reload-config)")
    wait_out("eta", "DECO_CONFIGURE 1")
    wait_bar_pixels("-eq", 0)
    after = geometry("eta")
    assert after[1] == before[1] - BAR and after[3] == before[3] + BAR, (before, after)
    machine.log(f"run 3 reload off: eta {before} -> {after}")
    alive()
    machine.succeed("systemctl is-active compositor")
    # A window mapped after off binds the kept global and is answered client_side.
    client("theta", "window", "theta", "server")
    wait_out("theta", "DECO_CONFIGURE 1")
    machine.sleep(1)
    assert bar_pixels() == 0, "a bar after decorations off"
    assert "restart required" not in swc_log()
    machine.succeed("systemctl stop compositor")
  '';
}
