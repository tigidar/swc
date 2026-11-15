{ pkgs, compositorPackage, swcmsgPackage, ... }:

# Focus indication, full compositor in a VM (headless output,
# pixman, real clients over the real socket, a virtual pointer).
#
# Run 1, `decorations: off`: the focused window, and only it, has the
# border (exactly the band of `borderPx` = 2 inside its rectangle); the
# pointer reaches the client on the border's pixels; a click moves the
# border, closing the focused window moves it to the next one (resized
# with it), an empty workspace and the session lock show none.
# Run 2, `decorations: on`: the focused window's bar is drawn normal, the
# unfocused one's shaded, no border on decorated windows; a click swaps
# them; a client that keeps CSD (never binds xdg-decoration) gets the
# border when focused; `focus.indicator: off` from overrides.json applied
# by reload-config removes every cue.
# Run 1: `Super+Ctrl+R`'s banner lets the pointer through to the
# client, and the session lock hides it; the key does nothing under the lock.
# A window alone on screen has no border (run 1: the first
# client, the survivor of close-focused); the border is `focus.colour`
# (default 7f1d1d), and overrides.json `focus.colour` + reload-config
# recolours a live border (run 2).

let
  overridesPath = "/tmp/swc-overrides.json";

  configOff = pkgs.writeText "swc-config-off.json" (builtins.toJSON { decorations = "off"; });
  configOn = pkgs.writeText "swc-config-on.json" (builtins.toJSON { decorations = "on"; });
  overridesEmpty = pkgs.writeText "overrides-empty.json" (builtins.toJSON { });
  overridesCueOff = pkgs.writeText "overrides-cue-off.json" (builtins.toJSON {
    focus = { indicator = "off"; };
  });
  overridesBlue = pkgs.writeText "overrides-blue.json" (builtins.toJSON {
    focus = { colour = "#4c9fd9"; };
  });

  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    export SWC_HEADLESS_OUTPUTS=1
    export SWC_VIRTUAL_INPUT=1
    export SWC_CONFIG=/tmp/swc-config.json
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

  # Pixels of one RGB colour (hex "rrggbb") inside x y w h of HEADLESS-1.
  countRegion = pkgs.writeShellScript "count-region" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils pkgs.grim ]}
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    ppm=$(mktemp)
    grim -t ppm -o HEADLESS-1 "$ppm"
    ${pkgs.python3}/bin/python3 -I ${./count-region.py} "$ppm" "$@"
    rm -f "$ppm"
  '';

  # Super+Ctrl+R over the virtual keyboard.
  reloadKey = pkgs.writeShellScript "reload-key" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    exec ${pkgs.wtype}/bin/wtype -M logo -M ctrl -k r -m ctrl -m logo
  '';

  startSwaylock = pkgs.writeShellScript "start-swaylock" ''
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    ${pkgs.util-linux}/bin/setsid ${pkgs.swaylock}/bin/swaylock --color 000000 > /tmp/swaylock.out 2>&1 &
  '';
in
pkgs.testers.runNixOSTest {
  name = "focus-cue-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [ "-vga" "none" ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [ compositorPackage swcmsgPackage ];

    fonts.packages = [ pkgs.dejavu_fonts ];

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
    };

    systemd.tmpfiles.rules = [ "d /run/user/1000 0700 testuser testuser -" ];

    security.pam.services.compositor.startSession = true;
    security.pam.services.swaylock = { };

    systemd.services.compositor = {
      description = "Scala Compositor (focus cue)";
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
    import shlex
    import time

    BAR = 34               # core.windows.Decoration.BarHeight
    PX = 2                 # FocusCue.DefaultBorderPx
    BORDER = "7f1d1d"      # FocusCue.DefaultBorderColour
    BLUE = "4c9fd9"        # overrides.json focus.colour in run 2
    BAR_BG = "2b303b"      # Decoration.Background (focused bar)
    BAR_SHADED = "1e2229"  # Decoration.Background shaded 30 % (unfocused bar)
    BANNER_OK = "1b5e20"   # ReloadBanner.OkBackground
    BANNER_ERR = "8b1a1a"  # ReloadBanner.ErrorBackground
    MAGENTA = "ff00ff"
    SCREEN = (0, 0, 1920, 1080)

    def as_user(cmd):
        return machine.succeed(f"su - testuser -c {json.dumps(cmd)}")

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    def wait_log(needle, timeout=15):
        machine.wait_until_succeeds(
            f"journalctl -t compositor --no-pager -o cat | grep -F -- {json.dumps(needle)}", timeout=timeout)

    def count(colour, rect):
        x, y, w, h = rect
        return int(as_user(f"${countRegion} {colour} {x} {y} {w} {h}").strip())

    def band(rect):
        _, _, w, h = rect
        return w * h - max(0, w - 2 * PX) * max(0, h - 2 * PX)

    def bar(rect):
        x, y, w, _ = rect
        return (x, y - BAR, w, BAR)

    def client(name, *args):
        as_user("${startClient} " + name + " " + " ".join(str(a) for a in args))

    def out(name):
        return machine.succeed(f"cat /tmp/{name}.out")

    def wait_out(name, needle, timeout=15):
        machine.wait_until_succeeds(f"grep -qF -- {json.dumps(needle)} /tmp/{name}.out", timeout=timeout)

    def windows():
        return json.loads(as_user("${swcmsg} list-windows")).get("windows", [])

    def geometry(title):
        for w in windows():
            if w.get("title") == title and w.get("geometry"):
                g = w["geometry"]
                return (g["x"], g["y"], g.get("w", g.get("width")), g.get("h", g.get("height")))
        return None

    def focused_id():
        return json.loads(as_user("${swcmsg} get-focused")).get("id")

    def id_of(title):
        return next(w["id"] for w in windows() if w.get("title") == title)

    def ptr(*args):
        as_user("${decoClientFg} ptr " + " ".join(str(a) for a in args))

    def click_centre(rect):
        x, y, w, h = rect
        ptr("abs", x + w // 2, y + h // 2, "press", "release")

    def until(pred, what, timeout=15):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if pred():
                return
            time.sleep(0.25)
        raise Exception("timed out: " + what)

    def border_only_on(title, others, colour=BORDER):
        g = geometry(title)
        until(lambda: count(colour, g) == band(g) and count(colour, SCREEN) == band(g),
              f"border {colour} exactly on {title} {g} (band {band(g)})")
        for o in others:
            assert count(colour, geometry(o)) == 0, f"border on unfocused {o}"

    def no_border(what):
        until(lambda: count(BORDER, SCREEN) == 0 and count(BLUE, SCREEN) == 0, f"no border: {what}")

    def window_at(x, y):
        for w in windows():
            g = w.get("geometry")
            if g and g["x"] <= x < g["x"] + g.get("w", g.get("width")) and g["y"] <= y < g["y"] + g.get("h", g.get("height")):
                return w["title"]
        raise Exception(f"no window at {x},{y}: {windows()}")

    def start(config, overrides):
        machine.succeed(f"install -m 0644 -o testuser -g users {config} /tmp/swc-config.json")
        machine.succeed(f"install -m 0644 -o testuser -g users {overrides} ${overridesPath}")
        machine.succeed("systemctl start compositor")
        machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
        machine.wait_until_succeeds("test -S /run/user/1000/wayland-0", timeout=30)

    def stop():
        machine.succeed("systemctl stop compositor")
        machine.succeed("pkill -9 swaylock || true; pkill -9 deco-client || true")
        machine.succeed("journalctl --rotate; journalctl --vacuum-time=1s")

    machine.wait_for_unit("multi-user.target")

    # ══ Run 1: decorations off — the border ════════════════════════════
    start("${configOff}", "${overridesEmpty}")
    wait_log("config: focus indicator auto, border 2 px, shade 30%, colour #7f1d1d")
    assert count(BORDER, SCREEN) == 0

    # ── A window alone on screen has no border ────────────────────────
    client("a", "window", "a", "nobind")
    wait_out("a", "MAPPED")
    until(lambda: focused_id() == id_of("a"), "a focused")
    ga = geometry("a")
    until(lambda: count(MAGENTA, ga) == ga[2] * ga[3], "a alone: every pixel is the client's")
    assert count(BORDER, SCREEN) == 0, "a border on the lone window"
    client("b", "window", "b", "nobind")
    wait_out("b", "MAPPED")
    until(lambda: focused_id() == id_of("b"), "b focused")
    border_only_on("b", ["a"])
    gb = geometry("b")
    assert count(MAGENTA, gb) == gb[2] * gb[3] - band(gb), "client pixels under the border only"
    machine.log(f"run 1: a {geometry('a')}, b {gb}, border band {band(gb)}")

    # ── the border lets the pointer through to the client ─────────────
    x, y, w, h = gb
    ptr("abs", x, y + h // 2, "press", "release")
    wait_out("b", "BUTTON 0 ")
    assert focused_id() == id_of("b")

    # ── A motion flood over the client, its CPU (utime + stime) ─
    FLOOD = 2400
    pid = machine.succeed("systemctl show compositor -p MainPID --value").strip()
    hz = int(machine.succeed("getconf CLK_TCK").strip())

    def cpu_ticks():
        f = machine.succeed(f"cat /proc/{pid}/stat").rsplit(")", 1)[1].split()
        return int(f[11]) + int(f[12])

    t0 = cpu_ticks()
    ptr("flood", FLOOD, x + 20, y + 20, w - 40, h - 40)
    cpu = (cpu_ticks() - t0) / hz
    machine.log(f"{FLOOD} motions, {cpu:.2f} s CPU")
    print(f"{FLOOD} motions, {cpu:.2f} s CPU")
    buttons = out("b").count("BUTTON")
    click_centre(gb)
    until(lambda: out("b").count("BUTTON") > buttons, "the click after the flood reached b")

    # ── a click moves the border ──────────────────────────────────────
    click_centre(geometry("a"))
    until(lambda: focused_id() == id_of("a"), "a focused by click")
    border_only_on("a", ["b"])

    # ── close the focused window: the survivor is alone: no border
    as_user("${swcmsg} close-focused")
    wait_out("a", "CLOSE")
    until(lambda: geometry("a") is None and geometry("b") == (0, 0, 1920, 1080), "b alone, full screen")
    no_border("b alone after close-focused")
    assert focused_id() == id_of("b"), "b focused"
    until(lambda: count(MAGENTA, SCREEN) == 1920 * 1080, "b alone: the whole screen is the client's")

    # ── a second window: the border is back, on the focused one ───────
    client("a2", "window", "a2", "nobind")
    wait_out("a2", "MAPPED")
    until(lambda: focused_id() == id_of("a2"), "a2 focused")
    border_only_on("a2", ["b"])

    # ── an empty workspace: no border; back: the border ───────────────
    as_user("${swcmsg} switch-workspace 2")
    no_border("an empty workspace")
    as_user("${swcmsg} switch-workspace 1")
    border_only_on("a2", ["b"])

    # ── The banner takes no pointer: a click on it reaches the client under it
    as_user("${reloadKey}")
    until(lambda: count(BANNER_OK, SCREEN) > 0, "the ok banner")
    under = window_at(960, 20)
    buttons = out(under).count("BUTTON")
    ptr("abs", 960, 20, "press", "release")
    until(lambda: out(under).count("BUTTON") > buttons, f"the click on the banner reached {under}")

    # ── session lock: no border on the locked screen ──────────────────
    # A new press first, so the banner is inside its 5 s when the lock comes.
    as_user("${reloadKey}")
    until(lambda: count(BANNER_OK, SCREEN) > 0, "the ok banner, second press")
    t_key = time.monotonic()
    as_user("${startSwaylock}")
    wait_log("session lock: locked", timeout=20)
    until(lambda: count(BORDER, SCREEN) == 0 and count(MAGENTA, SCREEN) == 0, "locked screen has no border")
    assert count(BANNER_OK, SCREEN) == 0, "the banner over the lock"
    locked_after = time.monotonic() - t_key
    machine.log(f"locked screen has no banner {locked_after:.2f} s after the key")
    assert locked_after < 4.5, f"the lock took {locked_after} s: the banner's own timer may have hidden it"
    # The key under the lock is the lock client's: no reload, no banner.
    as_user("${reloadKey}")
    time.sleep(1)
    assert count(BANNER_OK, SCREEN) == 0 and count(BANNER_ERR, SCREEN) == 0, "a banner from the key under the lock"

    # ── A reload that scales the output under the lock reconfigures
    # the lock surface instead of leaving swaylock drawn at its old size ────
    def reconfig_lines():
        return [l for l in swc_log().splitlines()
                if "session lock: surface on HEADLESS-1 reconfigured" in l]

    def set_overrides(obj):
        as_user(f"echo {shlex.quote(json.dumps(obj))} > ${overridesPath}")

    set_overrides({"outputs": {"HEADLESS-1": {"scale": 2}}})
    reply = as_user("${swcmsg} reload-config")
    assert '"type":"ok"' in reply, reply
    wait_log("session lock: surface on HEADLESS-1 reconfigured 960x540")
    assert len(reconfig_lines()) == 1, reconfig_lines()

    reply = as_user("${swcmsg} reload-config")
    assert '"type":"ok"' in reply, reply
    assert len(reconfig_lines()) == 1, reconfig_lines()

    machine.succeed("pgrep swaylock")
    machine.succeed("systemctl is-active --quiet compositor")
    stop()

    # ══ Run 2: decorations on — the bar shade ══════════════════════════
    start("${configOn}", "${overridesEmpty}")
    wait_log("config: decorations on")
    client("c", "window", "c", "server")
    wait_out("c", "DECO_CONFIGURE 2")
    wait_out("c", "MAPPED")
    client("d", "window", "d", "server")
    wait_out("d", "DECO_CONFIGURE 2")
    wait_out("d", "MAPPED")
    until(lambda: focused_id() == id_of("d"), "d focused")

    def bars_say(focused, unfocused):
        gf, gu = geometry(focused), geometry(unfocused)
        until(lambda: count(BAR_BG, bar(gf)) > 1000 and count(BAR_SHADED, bar(gf)) == 0
                      and count(BAR_SHADED, bar(gu)) > 1000 and count(BAR_BG, bar(gu)) == 0,
              f"{focused}'s bar normal, {unfocused}'s shaded")
        assert count(BORDER, SCREEN) == 0, "a border on a decorated window"

    bars_say("d", "c")
    machine.log(f"run 2: c {geometry('c')}, d {geometry('d')}")
    click_centre(geometry("c"))
    until(lambda: focused_id() == id_of("c"), "c focused by click")
    bars_say("c", "d")

    # ── a CSD client next to decorated ones: the border, both bars shaded
    client("e", "window", "e", "nobind")
    wait_out("e", "MAPPED")
    until(lambda: focused_id() == id_of("e"), "e focused")
    border_only_on("e", ["c", "d"])
    until(lambda: all(count(BAR_SHADED, bar(geometry(t))) > 1000 and count(BAR_BG, bar(geometry(t))) == 0
                      for t in ["c", "d"]), "both bars shaded")

    # ── focus.colour from overrides.json recolours the live border
    machine.succeed("install -m 0644 -o testuser -g users ${overridesBlue} ${overridesPath}")
    as_user("${swcmsg} reload-config")
    wait_log("config: focus indicator auto, border 2 px, shade 30%, colour #4c9fd9")
    border_only_on("e", ["c", "d"], colour=BLUE)
    assert count(BORDER, SCREEN) == 0, "the old colour after reload"

    # ── focus.indicator off (overrides.json, reload-config): no cue ───
    machine.succeed("install -m 0644 -o testuser -g users ${overridesCueOff} ${overridesPath}")
    as_user("${swcmsg} reload-config")
    wait_log("config: focus indicator off")
    until(lambda: count(BORDER, SCREEN) == 0 and count(BLUE, SCREEN) == 0 and count(BAR_SHADED, SCREEN) == 0
                  and count(BAR_BG, SCREEN) > 2000, "no cue with indicator off")
    machine.succeed("pgrep -f bin/compositor")
    stop()
  '';
}
