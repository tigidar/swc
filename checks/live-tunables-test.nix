{ pkgs, compositorPackage, swcmsgPackage, ... }:

# The live `set-idle-timeout` / `set-screen-off-timeout` IPC
# commands saturate instead of wrapping (Long overflow at `* 1000L`, `Int`
# wrap at the shell's `wl_event_source_timer_update`), and the
# `swc-apply-live` oneshot of `nix/modules/desktop-config.nix` reaches a
# running compositor. The systemd-service launch model of
# `checks/overrides-test.nix` (TTY/PAM, `SyslogIdentifier` + `journalctl -t`).
#
# Verifies, in order:
#   1. `set-idle-timeout 3`, no input → the idle lock fires within 10 s (the
#      unit stops); restarted for the rest of the checks.
#   2. `set-idle-timeout 9999999999999999` (overflow risk at `* 1000L`) → the
#      log line shows the saturated `2147483 s`, and the compositor is still
#      running 10 s later (it did NOT wrap negative and disarm).
#   3. `set-screen-off-timeout 2` → the screen-off log line, outputs commit
#      disabled; real input (injected keyboard event) brings them back on.
#   3b. `screen-cycle 9999999999999999` (overflow risk at the
#       dispatch clamp) → the log line shows the saturated `2147483 s` and no
#       new `commit enabled=1` within 5 s; `screen-cycle 0` then brings a new
#       `commit enabled=1` (the count before/after rule of (3)).
#   4. The packaged `swc.desktop` module: overrides.json sets
#      `idle.timeoutSeconds = 4` and `gamma = 0.5` over the system's `0` /
#      `1.0`; `systemctl start swc-apply-live` sends `reload-config`, which
#      keeps overrides.json's precedence (no `idle timeout off`, no
#      `reload-config: gamma 0.5 → 1.0`) — unlike the old oneshot's
#      `set-idle-timeout` / `gamma set` IPCs, which pushed the system's own
#      values and undid the override. The compositor still exits on idle
#      ~4 s later.
#   5. The overrides.json watcher (`swc.desktop.watchOverrides`):
#      `swc-watch-config` started as testuser (a user service, testuser
#      lingers so it outlives a compositor restart). With no `swcmsg
#      reload-config` call by the script: a `tmp` + `mv` write of gamma 0.5
#      → `reload-config: gamma 1.0 → 0.5` within 5 s; an in-place `>` write
#      adding ratio 0.7 → the ratio line; invalid JSON → the reload's failed
#      line, the watcher's `reload-config error` line (the reply
#      carries the outcome), the watcher still running; a valid write → `ok`
#      again and `swcmsg reload-config` rc 0; a theme that does not load → the
#      watcher's `reload-config error … applied; not applied: cursor theme`;
#      compositor stopped → the write's
#      refused connection is logged, compositor started → the next write
#      still applies.
#
# Before (1): the config file is a frontend of the same control
# plane. The compositor is not wanted by any target: the script writes
# overrides.json first, after the boot-time swc-apply-live has run.
#   0a. System file `idle.timeoutSeconds = 0`, overrides.json
#       `{"idle":{"timeoutSeconds":4}}` → boot line names the overrides file,
#       the compositor exits after ~4 s of no input.
#   0b. Restarted with `{}`; two foot windows; overrides
#       `{"gamma":0.5,"layout":{"masterStack":{"ratio":0.7}}}` +
#       `reload-config` → `reload-config: gamma` and `…ratio` lines, the two
#       windows split 0.7; then `{"gamma":"x",…"ratio":0.3}` → the failed
#       line names overrides.json, the split stays 0.7; `swcmsg reload-config`
#       exits 1 printing the same text.
#   0c. Restarted with `{"gamma":0.5}` on disk → bring-up
#       (`Outputs.onNewOutput`) applies it to the one output, exactly one
#       `[compositor] gamma:` line naming it; `screen-cycle 2`'s on commit
#       (`Outputs.setOutputsEnabled`) applies it again, one more line.
#   0c'. `Virtual-1`'s gamma LUT size is 0, so a `gamma`-changing
#       reload-config gets rc 1, `applied; not applied: output Virtual-1
#       gamma` (the other key of the same file still applies); the
#       identical reload again → rc 0. While the output is off (screen-cycle)
#       a `gamma`-changing reload gets no gamma item at all — it reaches the
#       output at the next power-on (0c), not at reload time.
#   0d. `Super+Ctrl+R` (QEMU keys, `grim` pixel count): a good file
#       → the ok banner; a second press with a rejected file replaces it and
#       restarts its timer; both colours 0 six s later; a `swcmsg reload-config`
#       shows no banner.
#   0e. `gamma set`/`gamma reset` run their effect before the reply,
#       as a reload does (0c') — on, `Virtual-1`'s LUT size 0 makes both rc 1
#       naming the output; off, no attempt, rc 0; a `reload-config` right
#       after a failed `gamma set`, with gamma unchanged in the file, has no
#       gamma item from it (`Server.gammaNotApplied` left clean).
#   0f. overrides.json `{"idle":{"timeoutSeconds":3600}}` over the
#       system file's `0` (running off) + `reload-config` on swc-ctl.sock →
#       rc 1, `idle.timeoutSeconds (needs privileged)`, one `ipc-denied`
#       ALARM line (`cmd=reload-config required=privileged`), no
#       `reload-config: idle.timeoutSeconds` line; the same reload on
#       swc.sock → `reload-config: idle.timeoutSeconds off → 3600 s`. (An
#       overrides `0` refuses nothing here: the system file's own value is
#       `0`, and below Privileged the key comes from the system file.)

let
  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    exec ${compositorPackage}/bin/compositor
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

  # Pixels of one RGB colour ("rr gg bb") on the screen.
  colourPixels = pkgs.writeShellScript "colour-pixels" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils pkgs.gnugrep pkgs.grim ]}
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    ppm=$(mktemp)
    grim -t ppm "$ppm"
    header=$(head -n 3 "$ppm" | wc -c)
    tail -c +$((header + 1)) "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $1$" || true
    rm -f "$ppm"
  '';

  overridesPath = "/home/testuser/.config/swc/overrides.json";
  json = name: v: pkgs.writeText name (builtins.toJSON v);
  bootOverrides     = json "overrides-boot.json"     { idle = { timeoutSeconds = 4; }; };
  emptyOverrides    = json "overrides-empty.json"    { };
  reloadOverrides   = json "overrides-reload.json"   { gamma = 0.5; layout = { masterStack = { ratio = 0.7; }; }; };
  badOverrides      = json "overrides-bad.json"      { gamma = "x"; layout = { masterStack = { ratio = 0.3; }; }; };
  applyLiveOverrides = json "overrides-apply-live.json" { idle = { timeoutSeconds = 4; }; gamma = 0.5; };
  # A boot gamma that reaches the output at bring-up and again
  # after a screen cycle (no other live key, so no reload-config noise).
  gammaOverrides    = json "overrides-gamma.json"    { gamma = 0.5; };
  # A gamma change while the output is off; no other live key.
  offGammaOverrides = json "overrides-off-gamma.json" { gamma = 0.3; };
  # `swcmsg check-config` runs reload-config's validator offline.
  badPointerOverrides = json "overrides-bad-pointer.json" { pointer = { accelSpeed = "x"; }; };
  # A misspelt key path (not a bad value) rejects the reload too.
  badKeyOverrides = json "overrides-bad-key.json" { idle = { timeoutSecond = 5; }; };
  # What `set-idle-timeout 3600` (Privileged) would do, through a Control reload.
  idleOverrides = json "overrides-idle.json" { idle = { timeoutSeconds = 3600; }; };
in
pkgs.testers.runNixOSTest {
  name = "live-tunables-test";

  nodes.machine = { pkgs, ... }: {
    imports = [ ../nix/modules/desktop-config.nix ];

    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [
      compositorPackage
      swcmsgPackage
      pkgs.foot
    ];

    fonts.packages = [ pkgs.dejavu_fonts ];

    swc.desktop = {
      # The module's default theme (Adwaita) is not on this VM's search path; every reload would fail on it.
      cursor.theme  = "default";
      enable        = true;
      package       = compositorPackage;
      swcmsgPackage = swcmsgPackage;
      user          = "testuser";
      idle.timeoutSeconds = 0;
      watchOverrides.enable = true;
    };
    # Started by scenario (5) only, so (0a)…(4) see no watcher-sent reloads.
    systemd.user.services.swc-watch-config.wantedBy = pkgs.lib.mkForce [ ];

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
      # The user manager (and so swc-watch-config) outlives a compositor restart.
      linger = true;
    };

    systemd.tmpfiles.rules = [ "d /run/user/1000 0700 testuser testuser -" ];

    security.pam.services.compositor = {
      startSession = true;
    };

    systemd.services.compositor = {
      description = "Scala Compositor";
      # Not wanted by any target: the test script writes overrides.json first.
      after    = [ "systemd-user-sessions.service" ];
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
    def count(needle):
        return int(machine.succeed(
            f"journalctl -t compositor --no-pager -o cat | grep -cF {needle!r} || true"))

    import json, shlex, time

    OV = "${overridesPath}"
    SYS = "/etc/swc/config.json"

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    def wait_log(needle, timeout=15):
        machine.wait_until_succeeds(
            f"journalctl -t compositor --no-pager -o cat | grep -qF -- {shlex.quote(needle)}", timeout=timeout)

    def put(src):
        machine.succeed(f"install -D -m 0644 -o testuser -g users {src} {OV}")

    def as_user(cmd):
        return machine.succeed(f"su - testuser -c {shlex.quote(cmd)}")

    def start():
        machine.succeed("systemctl start compositor")
        machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)

    def split():
        ws = [w["geometry"] for w in json.loads(as_user("${swcmsg} list-windows")).get("windows", [])
              if w.get("mapped") and w.get("geometry")]
        if len(ws) != 2:
            return None
        a, b = sorted(ws, key=lambda g: g["x"])
        wa, wb = a.get("w", a.get("width")), b.get("w", b.get("width"))
        return wa / (wa + wb)

    def wait_split(r):
        machine.wait_until_succeeds(
            "su - testuser -c '${swcmsg} list-windows' | grep -o '\"mapped\":true' | wc -l | grep -qx 2", timeout=30)
        for _ in range(30):
            got = split()
            if got is not None and abs(got - r) < 0.01:
                return got
            machine.sleep(1)
        raise Exception(f"split {split()} is not {r}")

    machine.wait_for_unit("multi-user.target")
    # The boot-time swc-apply-live has run (and found no compositor).
    machine.wait_until_succeeds("systemctl list-jobs | grep -q 'No jobs'", timeout=60)

    # ── (0a) overrides.json idle 4 s over the system file's 0 ──────────
    put("${bootOverrides}")
    # The unit is not wanted by anything, so systemd unloads it (and its
    # timestamps) once it exits: time the exit from the driver instead.
    t0 = time.monotonic()
    start()
    wait_log(f"[compositor] config: idle.timeoutSeconds 4 s ({OV})")
    assert f"[compositor] config: idle.screenOffTimeoutSec 420 s ({SYS})" in swc_log(), swc_log()
    machine.wait_until_fails("systemctl is-active --quiet compositor", timeout=15)
    elapsed = time.monotonic() - t0
    machine.log(f"idle exit {elapsed:.1f} s after start")
    assert 3.5 <= elapsed <= 15, elapsed

    # ── (0b) reload-config applies gamma and the master ratio live ────
    put("${emptyOverrides}")
    start()
    wait_log(f"[compositor] config: idle.timeoutSeconds off ({SYS})")
    as_user("${swcmsg} spawn ${pkgs.foot}/bin/foot")
    as_user("${swcmsg} spawn ${pkgs.foot}/bin/foot")
    machine.log(f"split before reload {wait_split(0.55):.3f}")
    put("${reloadOverrides}")
    # `Virtual-1`'s gamma LUT size is 0 — the gamma change in this
    # same file does not reach it, rc 1 naming it; the ratio key still applies.
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    machine.log(f"gamma-changing reload-config rc {rc}: {out}")
    assert rc == 1, (rc, out)
    assert "applied; not applied: output Virtual-1 gamma" in out, out
    wait_log("[compositor] reload-config: gamma 1.0 → 0.5")
    wait_log("[compositor] reload-config: layout.masterStack.ratio 0.55 → 0.7")
    machine.log(f"split after reload {wait_split(0.7):.3f}")
    machine.succeed("systemctl is-active --quiet compositor")

    # The identical reload (gamma already 0.5, no change this time) → rc 0.
    as_user("${swcmsg} reload-config")
    machine.log("identical reload after a gamma failure: rc 0 (no change, no retry)")

    # An invalid gamma: the whole reload is refused.
    put("${badOverrides}")
    # The reply is the reload's outcome — `Err` naming the file, rc 1.
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    machine.log(f"rejected reload-config rc {rc}: {out}")
    assert rc == 1, (rc, out)
    assert OV in out and "is not a number" in out, out
    wait_log(f"[compositor] reload-config: {OV}: config: gamma \"x\" is not a number; ignored; running configuration kept")
    assert "ratio 0.7 → 0.3" not in swc_log(), swc_log()
    machine.sleep(1)
    assert abs(split() - 0.7) < 0.01, split()
    machine.log("invalid gamma kept the running configuration")

    # ── swcmsg check-config runs the same validator offline ───
    put("${badPointerOverrides}")
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} check-config')}")
    machine.log(f"check-config rc {rc}: {out}")
    assert rc == 1, (rc, out)
    assert "accelSpeed" in out, out

    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    machine.log(f"rejected reload-config rc {rc}: {out}")
    assert rc == 1, (rc, out)
    assert "accelSpeed" in out, out
    wait_log(f"[compositor] reload-config: {OV}: config: pointer.accelSpeed \"x\" is not a number; ignored; running configuration kept")
    machine.succeed("systemctl is-active --quiet compositor")
    machine.log("check-config and reload-config both reject a bad pointer.accelSpeed; the running pointer settings kept (no partial apply)")

    put("${reloadOverrides}")
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} check-config')}")
    machine.log(f"check-config rc {rc}: {out}")
    assert rc == 0, (rc, out)
    assert out.strip().startswith("swcmsg: check-config: ok"), out
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    assert rc == 0, (rc, out)
    machine.log("a valid overrides file: check-config ok, then reload-config applied")

    # ── idle.timeoutSecond (a typo for timeoutSeconds) rejects
    #    the reload too, not silently ignored as an unknown key ───────────
    put("${badKeyOverrides}")
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} check-config')}")
    machine.log(f"check-config rc {rc}: {out}")
    assert rc == 1, (rc, out)
    assert "idle.timeoutSecond" in out, out

    mark = len(swc_log())
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    machine.log(f"rejected reload-config rc {rc}: {out}")
    assert rc == 1, (rc, out)
    assert "idle.timeoutSecond" in out, out
    wait_log(f"[compositor] reload-config: {OV}: config: idle.timeoutSecond is not a known config key; ignored; running configuration kept")
    assert "idle.timeoutSeconds" not in swc_log()[mark:], swc_log()[mark:]
    machine.succeed("systemctl is-active --quiet compositor")
    machine.log("check-config and reload-config both reject idle.timeoutSecond; the running idle timeout kept (no partial apply)")

    # ── (0d) Super+Ctrl+R's outcome on the screen ───────────────────────
    BANNER_OK = "1b 5e 20"     # ReloadBanner.OkBackground
    BANNER_ERR = "8b 1a 1a"    # ReloadBanner.ErrorBackground

    def pixels(colour):
        return int(as_user(f"${colourPixels} {shlex.quote(colour)}").strip())

    def wait_pixels(colour, timeout=4):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            n = pixels(colour)
            if n > 0:
                return n
            time.sleep(0.1)
        raise Exception(f"no {colour} pixels within {timeout} s")

    # (0b) left gamma at 0.5; without the overrides key this reload
    # reads the system file's own gamma (1.0) — a real change it cannot apply
    # (LUT size 0) and not what this scenario tests. `gamma reset`'s
    # own effect now runs before its reply, so it exits 1 here (Virtual-1's
    # LUT size 0) — not what this reset is for, so the rc is ignored.
    machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} gamma reset')}")
    put("${emptyOverrides}")
    assert (pixels(BANNER_OK), pixels(BANNER_ERR)) == (0, 0)
    t_first = time.monotonic()
    machine.send_key("ctrl-meta_l-r")
    ok_px = wait_pixels(BANNER_OK)
    assert pixels(BANNER_ERR) == 0
    machine.log(f"good file: {ok_px} ok-colour pixels, 0 error-colour")

    # A second press inside the first's 5 s: the text and the colour replaced.
    put("${badKeyOverrides}")
    t_second = time.monotonic()
    machine.send_key("ctrl-meta_l-r")
    err_px = wait_pixels(BANNER_ERR)
    assert pixels(BANNER_OK) == 0
    machine.log(f"rejected file: {err_px} error-colour pixels, 0 ok-colour, press {t_second - t_first:.2f} s after the first")

    # Past the first press's deadline, inside the second's: the timer restarted.
    time.sleep(max(0, t_first + 5.5 - time.monotonic()))
    sampled = time.monotonic() - t_second
    assert sampled < 4.5, f"sampled {sampled} s after the second press: not inside its 5 s"
    assert pixels(BANNER_ERR) > 0, "the second press did not restart the timer"
    machine.log(f"the banner still up {sampled:.2f} s after the second press")
    time.sleep(max(0, t_second + 6 - time.monotonic()))
    assert (pixels(BANNER_OK), pixels(BANNER_ERR)) == (0, 0)
    machine.log("both banner colours 0 six s after the key")

    # The key only: an IPC client has its reply.
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    assert rc == 1 and "idle.timeoutSecond" in out, (rc, out)
    assert (pixels(BANNER_OK), pixels(BANNER_ERR)) == (0, 0)
    put("${emptyOverrides}")
    as_user("${swcmsg} reload-config")
    machine.sleep(1)
    assert (pixels(BANNER_OK), pixels(BANNER_ERR)) == (0, 0)
    machine.log("swcmsg reload-config, rejected and applied, shows no banner")

    # ── (0c) gamma reaches the output at bring-up, and again
    #    when it comes back on after a screen cycle ─────────────────────
    machine.succeed("systemctl stop compositor")
    put("${gammaOverrides}")
    gamma_before = count("[compositor] gamma:")
    start()
    wait_log(f"[compositor] config: gamma 0.5 ({OV})")
    machine.wait_until_succeeds(
        f"[ $(journalctl -t compositor --no-pager -o cat | grep -cF '[compositor] gamma:') -eq {gamma_before + 1} ]",
        timeout=10)
    machine.log("bring-up applied gamma once, naming the output")
    on_before = count("commit enabled=1")
    machine.succeed("su - testuser -c '${swcmsg} screen-cycle 2'")
    machine.wait_until_succeeds(
        f"[ $(journalctl -t compositor --no-pager -o cat | grep -cF 'commit enabled=1') -gt {on_before} ]",
        timeout=10)
    assert count("[compositor] gamma:") == gamma_before + 2, swc_log()
    machine.log("screen-cycle's on commit re-applied gamma once more")

    # ── (0c') a reload that changes gamma while the output is off
    #    gets no gamma item — it reaches the output at the next power-on
    #    (0c), not at reload time ───────────────────────────────────────
    off_before2 = count("commit enabled=0")
    machine.succeed("su - testuser -c '${swcmsg} screen-cycle 999'")
    machine.wait_until_succeeds(
        f"[ $(journalctl -t compositor --no-pager -o cat | grep -cF 'commit enabled=0') -gt {off_before2} ]",
        timeout=10)
    put("${offGammaOverrides}")
    gamma_lines_before = count("[compositor] gamma:")
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    machine.log(f"reload-config while off rc {rc}: {out}")
    assert rc == 0, (rc, out)
    assert "gamma" not in out, out
    wait_log("[compositor] reload-config: gamma 0.5 → 0.3")
    assert count("[compositor] gamma:") == gamma_lines_before, swc_log()
    machine.log("reload while off: no gamma item, no attempt on the off output")

    on_before2 = count("commit enabled=1")
    machine.succeed("su - testuser -c '${swcmsg} screen-cycle 0'")
    machine.wait_until_succeeds(
        f"[ $(journalctl -t compositor --no-pager -o cat | grep -cF 'commit enabled=1') -gt {on_before2} ]",
        timeout=10)
    machine.log("screen-cycle 0 brought the output back on; power-on applies the new gamma (0c)")

    # ── (0e) `gamma set`/`gamma reset` run their effect before the
    #    reply, same as `reload-config` (0c') — `Virtual-1`'s LUT size 0
    #    makes the on-output case rc 1 naming the output; off, there is no
    #    attempt, so rc 0; and a reload right after a failed `gamma set`
    #    that does not itself touch gamma gets no gamma item from it ──────
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} gamma set 0.5')}")
    machine.log(f"gamma set 0.5, output on: rc {rc}: {out}")
    assert rc == 1 and "not applied: output Virtual-1 gamma" in out, (rc, out)

    put("${gammaOverrides}")
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    machine.log(f"reload-config right after the failed gamma set, gamma unchanged in the file: rc {rc}: {out}")
    assert rc == 0, (rc, out)
    assert "gamma" not in out, out
    machine.log("the failed gamma set left no gamma item for the next reload")

    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} gamma reset')}")
    machine.log(f"gamma reset, output on: rc {rc}: {out}")
    assert rc == 1 and "not applied: output Virtual-1 gamma" in out, (rc, out)

    off_before3 = count("commit enabled=0")
    machine.succeed("su - testuser -c '${swcmsg} screen-cycle 999'")
    machine.wait_until_succeeds(
        f"[ $(journalctl -t compositor --no-pager -o cat | grep -cF 'commit enabled=0') -gt {off_before3} ]",
        timeout=10)
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} gamma set 0.5')}")
    machine.log(f"gamma set 0.5, output off: rc {rc}: {out}")
    assert rc == 0 and "gamma" not in out, (rc, out)
    machine.log("gamma set, output off: no attempt, no gamma item")

    on_before3 = count("commit enabled=1")
    machine.succeed("su - testuser -c '${swcmsg} screen-cycle 0'")
    machine.wait_until_succeeds(
        f"[ $(journalctl -t compositor --no-pager -o cat | grep -cF 'commit enabled=1') -gt {on_before3} ]",
        timeout=10)
    machine.log("screen-cycle 0 brought the output back on")

    # ── (0f) a Control reload does not apply the overrides'
    #    idle.timeoutSeconds (set-idle-timeout is Privileged); running and
    #    system file both off ─────────────────────────────────────────────
    put("${idleOverrides}")
    alarm = "[ipc] ALARM kind=ipc-denied socket=swc-ctl.sock granted=control"
    alarms_before = count(alarm)
    idle_lines_before = count("reload-config: idle.timeoutSeconds")
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} --socket swc-ctl.sock reload-config')}")
    machine.log(f"reload-config on swc-ctl.sock, overrides idle 3600: rc {rc}: {out}")
    assert rc == 1 and "idle.timeoutSeconds (needs privileged)" in out, (rc, out)
    machine.wait_until_succeeds(
        "[ $(journalctl -t compositor --no-pager -o cat | grep -cE "
        "'\\[ipc\\] ALARM kind=ipc-denied socket=swc-ctl\\.sock granted=control pid=[0-9]+ cmd=reload-config required=privileged') -eq 1 ]",
        timeout=5)
    assert count(alarm) == alarms_before + 1, swc_log()
    assert count("reload-config: idle.timeoutSeconds") == idle_lines_before, swc_log()
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    machine.log(f"reload-config on swc.sock, overrides idle 3600: rc {rc}: {out}")
    assert "needs privileged" not in out, out
    wait_log("[compositor] reload-config: idle.timeoutSeconds off → 3600 s", timeout=5)
    machine.log("a Control reload refused the overrides' idle 3600 with one alarm; the Privileged reload applied it")

    put("${emptyOverrides}")

    # ── (1) set-idle-timeout 3, no input → the lock fires within 10 s ───
    machine.succeed("su - testuser -c '${swcmsg} set-idle-timeout 3'")
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qF '[compositor] idle timeout 3 s'", timeout=10)
    machine.wait_until_fails("systemctl is-active --quiet compositor", timeout=10)
    machine.log("idle lock fired from a live-set 3 s timeout")

    # Restart for the rest of the checks (idle disabled again by default).
    machine.succeed("systemctl start compositor")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)

    # ── (2) a huge seconds value saturates instead of overflowing ───────
    machine.succeed("su - testuser -c '${swcmsg} set-idle-timeout 9999999999999999'")
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qF '[compositor] idle timeout 2147483 s'", timeout=10)
    machine.sleep(10)
    machine.succeed("systemctl is-active --quiet compositor")
    machine.log("saturated 2147483 s timeout did not wrap negative; compositor still running")

    # ── (3) screen-off timeout fires, then real input brings outputs back ─
    # Count before, not a bare presence grep: boot already logged an
    # enabled=0/enabled=1 pair bringing the output up, so a plain `grep -q`
    # would match that stale pair instead of waiting for a NEW commit.
    off_before = count("commit enabled=0")
    on_before = count("commit enabled=1")
    machine.succeed("su - testuser -c '${swcmsg} set-screen-off-timeout 2'")
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qF '[compositor] screen-off timeout 2 s'", timeout=10)
    machine.wait_until_succeeds(
        f"[ $(journalctl -t compositor --no-pager -o cat | grep -cF 'commit enabled=0') -gt {off_before} ]",
        timeout=15)
    machine.log("screen-off timeout powered the output off")
    machine.send_key("shift")
    machine.wait_until_succeeds(
        f"[ $(journalctl -t compositor --no-pager -o cat | grep -cF 'commit enabled=1') -gt {on_before} ]",
        timeout=15)
    machine.log("input brought the output back on")

    # ── (3b) screen-cycle: a huge seconds value saturates instead of
    #        overflowing negative into an immediate re-arm ───────────────
    # (3)'s 2 s screen-off timeout is still armed; disable it first so the
    # 5 s no-input sleep below does not re-trigger it mid-scenario (which
    # would set screenOff and make the final screen-cycle 0 a no-op "stays
    # off" instead of a commit enabled=1).
    machine.succeed("su - testuser -c '${swcmsg} set-screen-off-timeout 0'")
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qF '[compositor] screen-off timeout off'", timeout=10)
    on_before_cycle = count("commit enabled=1")
    machine.succeed("su - testuser -c '${swcmsg} screen-cycle 9999999999999999'")
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qF "
        "'[compositor] screen cycle: off 1 outputs, on in 2147483 s'",
        timeout=10)
    machine.sleep(5)
    assert count("commit enabled=1") == on_before_cycle, swc_log()
    machine.log("saturated 2147483 s screen cycle did not wrap negative into an immediate re-arm")
    machine.succeed("su - testuser -c '${swcmsg} screen-cycle 0'")
    machine.wait_until_succeeds(
        f"[ $(journalctl -t compositor --no-pager -o cat | grep -cF 'commit enabled=1') -gt {on_before_cycle} ]",
        timeout=10)
    machine.log("screen-cycle 0 brought the output back on")

    # ── (4) packaged swc.desktop module: swc-apply-live's reload-config keeps
    #        overrides.json's precedence instead of reverting to the
    #        system's own values ─────────────────────────────────────────
    # Fresh restart: (2) left idle.timeoutSeconds saturated and (3) left
    # screen-off at 2 s, neither "off" / "1.0" — a clean boot (overrides.json
    # is still emptyOverrides on disk) gets back to the system's own 0 / 1.0.
    machine.succeed("systemctl restart compositor")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
    put("${applyLiveOverrides}")
    t4 = time.monotonic()
    # Gamma does not reach Virtual-1 (LUT size 0); idle still applies.
    rc, out = machine.execute(f"su - testuser -c {shlex.quote('${swcmsg} reload-config')}")
    assert rc == 1 and "applied; not applied: output Virtual-1 gamma" in out, (rc, out)
    wait_log("[compositor] reload-config: idle.timeoutSeconds off → 4 s")
    wait_log("[compositor] reload-config: gamma 1.0 → 0.5")
    before = swc_log()
    machine.succeed("systemctl start swc-apply-live")
    machine.sleep(2)
    new_lines = swc_log()[len(before):]
    assert "idle timeout off" not in new_lines, new_lines
    assert "reload-config: gamma 0.5 → 1.0" not in new_lines, new_lines
    machine.log("swc-apply-live's reload-config kept overrides.json's idle=4s/gamma=0.5 live")
    machine.wait_until_fails("systemctl is-active --quiet compositor", timeout=15)
    elapsed = time.monotonic() - t4
    machine.log(f"idle exit {elapsed:.1f} s after overrides.json set idle.timeoutSeconds=4; swc-apply-live did not disarm it")
    assert 3.5 <= elapsed <= 15, elapsed

    # ── (5) swcmsg watch-config: each write applies, no reload by the script ─
    def wait_new(needle, mark, timeout=5):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if needle in swc_log()[mark:]:
                return time.monotonic()
            time.sleep(0.25)
        raise Exception(f"{needle!r} not logged within {timeout} s; new lines: {swc_log()[mark:]}")

    def watch_log():
        return machine.succeed("journalctl _SYSTEMD_USER_UNIT=swc-watch-config.service --no-pager -o cat")

    def write_mv(v):
        as_user(f"printf '%s' {shlex.quote(json.dumps(v))} > {OV}.tmp && mv {OV}.tmp {OV}")

    def write_in_place(text):
        as_user(f"printf '%s' {shlex.quote(text)} > {OV}")

    put("${emptyOverrides}")
    # `install -D` ran as root: the user's writer needs its own directory.
    machine.succeed(f"chown testuser:users {shlex.quote(OV.rsplit('/', 1)[0])}")
    start()
    wait_log(f"[compositor] config: idle.timeoutSeconds off ({SYS})")
    machine.wait_for_unit("user@1000.service")
    user_ctl = "systemctl --machine=testuser@ --user"
    exec_start = machine.succeed(f"{user_ctl} show -p ExecStart swc-watch-config")
    assert "/bin/swcmsg watch-config" in exec_start, exec_start
    machine.succeed(f"{user_ctl} start swc-watch-config")
    machine.wait_until_succeeds(
        f"journalctl _SYSTEMD_USER_UNIT=swc-watch-config.service -o cat | grep -qF 'watching {OV}'", timeout=15)

    # (5a) tmp + mv: one reload, within 5 s.
    mark = len(swc_log())
    t5 = time.monotonic()
    write_mv({"gamma": 0.5})
    took = wait_new("[compositor] reload-config: gamma 1.0 → 0.5", mark) - t5
    machine.log(f"tmp+mv write applied {took:.2f} s later")
    # Gamma does not reach Virtual-1 (LUT size 0) — the watcher
    # sees the reply's `error`, not `ok` (it still applied: no other key here).
    machine.wait_until_succeeds(
        f"journalctl _SYSTEMD_USER_UNIT=swc-watch-config.service -o cat | "
        f"grep -F '{OV} changed; reload-config error' | "
        f"grep -qF 'applied; not applied: output Virtual-1 gamma'", timeout=5)

    # (5b) an in-place `>` write.
    mark = len(swc_log())
    write_in_place('{"gamma":0.5,"layout":{"masterStack":{"ratio":0.7}}}')
    wait_new("[compositor] reload-config: layout.masterStack.ratio 0.55 → 0.7", mark)

    # (5c) invalid JSON: the reload's failed line; the watcher keeps running.
    mark = len(swc_log())
    write_in_place('{"gamma": 0.3,')
    wait_new(f"[compositor] reload-config: {OV}: config: {OV}: invalid JSON", mark)
    assert "gamma 0.5 → 0.3" not in swc_log()[mark:], swc_log()[mark:]
    machine.succeed("pgrep -f 'swcmsg watch-config'")
    # The watcher sees the refusal in the reply, not only the journal.
    machine.wait_until_succeeds(
        f"journalctl _SYSTEMD_USER_UNIT=swc-watch-config.service -o cat | grep -F '{OV} changed; reload-config error' | grep -qF 'invalid JSON'", timeout=5)
    machine.log("invalid JSON refused the reload; the watcher logged the error and is still running")
    # (5c') a valid write afterwards: `reload-config ok` again, and swcmsg rc 0.
    oks = watch_log().count("reload-config ok")
    write_mv({"gamma": 0.5})
    machine.wait_until_succeeds(
        f"test $(journalctl _SYSTEMD_USER_UNIT=swc-watch-config.service -o cat | grep -cF 'reload-config ok') -gt {oks}", timeout=5)
    as_user("${swcmsg} reload-config")

    # (5c2) an apply-time failure reaches the watcher as an error, no WatchConfig change.
    write_mv({"gamma": 0.5, "cursor": {"theme": "nonexistent"}})
    machine.wait_until_succeeds(
        f"journalctl _SYSTEMD_USER_UNIT=swc-watch-config.service -o cat | grep -F '{OV} changed; reload-config error' | grep -qF 'applied; not applied: cursor theme'", timeout=5)
    machine.log(machine.succeed(
        "journalctl _SYSTEMD_USER_UNIT=swc-watch-config.service -o cat | grep -F 'applied; not applied'"))

    # (5d) compositor down: the refused connection is logged, the watch goes on;
    #      compositor back up: the next write still applies.
    machine.succeed("systemctl stop compositor")
    write_mv({})
    machine.wait_until_succeeds(
        "journalctl _SYSTEMD_USER_UNIT=swc-watch-config.service -o cat | grep -qF 'reload-config error cannot connect to'", timeout=5)
    machine.succeed("pgrep -f 'swcmsg watch-config'")
    start()
    wait_log(f"[compositor] config: idle.timeoutSeconds off ({SYS})")
    mark = len(swc_log())
    write_mv({"gamma": 0.5})
    wait_new("[compositor] reload-config: gamma 1.0 → 0.5", mark)
    machine.log("after a compositor restart the watcher's next reload reached the compositor")
    machine.log(watch_log())

    # SIGTERM (systemctl stop) exits 0: the unit is inactive, not failed.
    machine.succeed(f"{user_ctl} stop swc-watch-config")
    result = machine.succeed(f"{user_ctl} show -p Result --value swc-watch-config").strip()
    assert result == "success", result
    machine.succeed("systemctl stop compositor")
  '';
}
