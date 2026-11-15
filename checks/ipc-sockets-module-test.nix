{ pkgs, compositorPackage, swcmsgPackage, ... }:

# The packaged module's IPC grant (ADR compositor-adr-0003
# decision 6). `swc.desktop.ipcSockets` is the only way a host on the module
# sets `ipcSockets`, and the GUI overlay cannot set either system-only key
# (`core.config.ConfigOverrides.SystemOnly`: `ipcSockets`, `agent`).
#
# Verifies:
#   (b) A guiOverlay holding `ipcSockets` (swc-ro.sock widened to privileged)
#       and `agent`, with `swc.desktop.agent = null`, yields a file with
#       neither key, and a compositor on that file still listens on
#       swc-ro.sock at tier=observe.
#   (a) With `swc.desktop.ipcSockets = { "swc.sock" = "control"; }` (the VM's
#       /etc/swc/config.json) swc.sock listens at tier=control, and `spawn`
#       is denied on swc.sock, swc-ctl.sock and swc-ro.sock — rc 1,
#       `"type":"denied"`, `"required":"privileged"`, one
#       `[ipc] ALARM kind=ipc-denied` line each, nothing spawned.
#   (c) Node `forced`: an /etc/swc/config.json written past the
#       module's validation (`lib.mkForce` on the etc entry's source) whose
#       grant cannot be read — `{"ipcSockets":{"swc.sock":"Off"}}` — is the
#       narrowest grant, not the widest: no /run/user/1000/swc.sock, the
#       `; socket off` warning in the journal, `spawn` rc 1 on swc-ctl.sock
#       and swc-ro.sock (and on the absent default socket), nothing spawned.
#   (d) Node `follow`: with `swc.desktop.ipcSockets =
#       { "swc.sock" = "off"; }` and `watchOverrides.enable` the module's two
#       IPC clients follow the grant to swc-ctl.sock: a write of
#       overrides.json (`layout.masterStack.ratio` 0.7) is applied by the
#       compositor and `swc-watch-config` logs `reload-config ok`; `systemctl
#       start swc-apply-live` logs the reload's reply, `"type":"ok"` at
#       `"tier":"control"`; both units name `--socket swc-ctl.sock`.

let
  base = {
    enable        = true;
    package       = compositorPackage;
    swcmsgPackage = swcmsgPackage;
    user          = "testuser";
    # The module's default theme (Adwaita) is not on this VM's search path.
    cursor = { theme = "default"; size = 24; };
  };

  grantCase = base // {
    ipcSockets = { "swc.sock" = "control"; };
  };

  followCase = base // {
    ipcSockets = { "swc.sock" = "off"; };
    watchOverrides.enable = true;
  };

  overlayCase = base // {
    agent = null;
    guiOverlay = {
      enable = true;
      path   = builtins.toFile "gui-system-only.json" (builtins.toJSON {
        ipcSockets = { "swc-ro.sock" = "privileged"; };
        agent      = { command = [ "/bin/false" ]; };
        layout.masterStack.ratio = 0.65;
      });
    };
  };

  # The module's file alone: only this attribute of the evaluation is forced.
  fileOf = desktop:
    (pkgs.nixos {
      imports = [ ../nix/modules/desktop-config.nix ];
      boot.isContainer = true;
      system.stateVersion = "25.05";
      swc.desktop = desktop;
    }).config.environment.etc."swc/config.json".source;

  overlayFile = fileOf overlayCase;

  launcher = name: extraEnv: pkgs.writeShellScript "start-compositor-${name}" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    ${extraEnv}
    exec ${compositorPackage}/bin/compositor
  '';

  swcmsg = pkgs.writeShellScript "swcmsg-wrapper" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    exec ${swcmsgPackage}/bin/swcmsg "$@"
  '';

  service = name: exec: {
    description = "Scala Compositor (${name})";
    after    = [ "systemd-user-sessions.service" ];
    conflicts = [ "getty@tty1.service" ];
    serviceConfig = {
      ExecStart = exec;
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

  badGrantFile = pkgs.writeText "bad-grant.json" ''{"ipcSockets":{"swc.sock":"Off"}}'';

  common = { ... }: {
    imports = [ ../nix/modules/desktop-config.nix ];

    virtualisation.qemu.options = [
      "-vga" "none"
      "-device" "virtio-gpu-pci"
    ];
    virtualisation.memorySize = 2048;

    hardware.graphics.enable = true;

    environment.systemPackages = [ compositorPackage swcmsgPackage pkgs.jq ];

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

    # (a): /etc/swc/config.json, the grant option's file.
    systemd.services.compositor = service "grant" (launcher "grant" "");
    # (b): the overlay case's file, built by the same module.
    systemd.services.compositor-overlay =
      service "overlay" (launcher "overlay" "export SWC_CONFIG=${overlayFile}");
  };
in
pkgs.testers.runNixOSTest {
  name = "ipc-sockets-module-test";

  nodes.machine = { ... }: {
    imports = [ common ];
    swc.desktop = grantCase;
  };

  # (c): the same host, its /etc/swc/config.json replaced after the module's
  # build-time check-config — the hand-written file the module cannot vet.
  nodes.forced = { ... }: {
    imports = [ common ];
    swc.desktop = base;
    environment.etc."swc/config.json".source = pkgs.lib.mkForce badGrantFile;
  };

  # (d): no swc.sock at all; the live-apply clients are the module's own.
  nodes.follow = { ... }: {
    imports = [ common ];
    swc.desktop = followCase;
    # The user manager (and so swc-watch-config) starts at boot.
    users.users.testuser.linger = true;
  };

  testScript = ''
    import json, shlex

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    machine.wait_for_unit("multi-user.target")

    # ── (b) the overlay's system-only keys never reach the file ─────────
    keys = machine.succeed("jq 'has(\"ipcSockets\"), has(\"agent\")' ${overlayFile}")
    machine.log(f"overlay file: has(ipcSockets), has(agent) -> {keys.split()}")

    machine.succeed("systemctl start compositor-overlay")
    machine.wait_until_succeeds("test -S /run/user/1000/swc-ro.sock", timeout=30)
    listening = [l for l in swc_log().splitlines() if "listening on" in l]
    machine.log("overlay case: " + " | ".join(listening))
    assert "[ipc] listening on /run/user/1000/swc-ro.sock tier=observe" in listening, listening
    assert keys.split() == ["false", "false"], keys
    machine.succeed("systemctl stop compositor-overlay")
    machine.wait_until_succeeds("! pgrep -x compositor", timeout=30)

    # ── (a) swc.desktop.ipcSockets: swc.sock at control, spawn unreachable ─
    machine.succeed("jq -e '.ipcSockets == {\"swc.sock\":\"control\"}' /etc/swc/config.json")
    seen = len(swc_log().splitlines())
    machine.succeed("systemctl start compositor")
    machine.wait_until_succeeds("test -S /run/user/1000/swc-ro.sock", timeout=30)
    machine.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qF '[ipc] listening on /run/user/1000/swc.sock tier=control'",
        timeout=30)

    for sock in ["swc.sock", "swc-ctl.sock", "swc-ro.sock"]:
        marker = f"/tmp/spawned-{sock}"
        rc, out = machine.execute(f"su - testuser -c '${swcmsg} --socket {sock} spawn touch {marker}'")
        machine.log(f"spawn on {sock}: rc {rc}: {out.strip()}")
        assert rc == 1, (sock, rc, out)
        assert '"type":"denied"' in out, (sock, out)
        assert '"required":"privileged"' in out, (sock, out)
        machine.sleep(1)
        machine.fail(f"test -e {marker}")

    alarms = [l for l in swc_log().splitlines()[seen:] if l.startswith("[ipc] ALARM kind=ipc-denied")]
    for l in alarms:
        machine.log(l)
    for sock in ["swc.sock", "swc-ctl.sock", "swc-ro.sock"]:
        hits = [l for l in alarms if f"socket={sock} " in l and "cmd=spawn required=privileged" in l]
        assert len(hits) == 1, (sock, alarms)
    assert len(alarms) == 3, alarms

    # ── (c) an unreadable grant in /etc/swc/config.json is the narrowest one ──
    forced.wait_for_unit("multi-user.target")
    forced.succeed("cmp /etc/swc/config.json ${badGrantFile}")
    forced.log("forced: /etc/swc/config.json = " + forced.succeed("cat /etc/swc/config.json").strip())
    forced.succeed("systemctl start compositor")
    forced.wait_until_succeeds("test -S /run/user/1000/swc-ro.sock", timeout=30)
    forced.succeed("test -S /run/user/1000/swc-ctl.sock")
    forced.fail("test -e /run/user/1000/swc.sock")
    forced.log("forced: no /run/user/1000/swc.sock; swc-ctl.sock and swc-ro.sock present")

    warning = '[compositor] config: ipcSockets.swc.sock "Off" is not privileged|control|observe|off; socket off'
    forced_log = forced.succeed("journalctl -t compositor --no-pager -o cat").splitlines()
    for l in forced_log:
        if "ipcSockets" in l or l.startswith("[ipc] "):
            forced.log("forced journal: " + l)
    assert warning in forced_log, forced_log
    assert "[ipc] swc.sock off (config)" in forced_log, forced_log
    assert not [l for l in forced_log if "tier=privileged" in l], forced_log

    marker = "/tmp/spawned-forced"
    rc, out = forced.execute(f"su - testuser -c '${swcmsg} spawn touch {marker}' 2>&1")
    forced.log(f"forced: spawn on the default socket: rc {rc}: {out.strip()}")
    assert rc == 1, (rc, out)
    for sock in ["swc-ctl.sock", "swc-ro.sock"]:
        rc, out = forced.execute(f"su - testuser -c '${swcmsg} --socket {sock} spawn touch {marker}'")
        forced.log(f"forced: spawn on {sock}: rc {rc}: {out.strip()}")
        assert rc == 1, (sock, rc, out)
        assert '"type":"denied"' in out, (sock, out)
        assert '"required":"privileged"' in out, (sock, out)
    forced.sleep(1)
    forced.fail(f"test -e {marker}")
    forced.log(f"forced: {marker} never appeared: spawn is unreachable at every entry point")

    # ── (d) swc.sock off — the module's live-apply clients use swc-ctl.sock ──
    OV = "/home/testuser/.config/swc/overrides.json"
    watch_journal = "journalctl _SYSTEMD_USER_UNIT=swc-watch-config.service --no-pager -o cat"
    apply_journal = "journalctl -u swc-apply-live.service --no-pager -o cat"

    follow.wait_for_unit("multi-user.target")
    # The boot-time swc-apply-live has run (and found no compositor).
    follow.wait_until_succeeds("systemctl list-jobs | grep -q 'No jobs'", timeout=60)
    follow.succeed("jq -e '.ipcSockets == {\"swc.sock\":\"off\"}' /etc/swc/config.json")
    follow.wait_for_unit("user@1000.service")
    follow.wait_until_succeeds(f"{watch_journal} | grep -qF 'watching {OV}'", timeout=30)

    follow.succeed("systemctl start compositor")
    follow.wait_until_succeeds("test -S /run/user/1000/swc-ctl.sock", timeout=30)
    follow.fail("test -e /run/user/1000/swc.sock")
    follow.wait_until_succeeds(
        "journalctl -t compositor --no-pager -o cat | grep -qxF '[ipc] swc.sock off (config)'", timeout=30)

    # The watcher: one write of overrides.json, applied by the compositor.
    write = "printf '%s' " + shlex.quote(json.dumps({"layout": {"masterStack": {"ratio": 0.7}}})) + f" > {OV}.tmp && mv {OV}.tmp {OV}"
    follow.succeed(f"su - testuser -c {shlex.quote(write)}")
    follow.wait_until_succeeds(f"{watch_journal} | grep -qF '{OV} changed; reload-config'", timeout=15)
    watched = [l for l in follow.succeed(watch_journal).splitlines() if "changed; reload-config" in l]
    for l in watched:
        follow.log("follow: swc-watch-config: " + l)
    assert watched == [f"swcmsg: watch-config: {OV} changed; reload-config ok"], watched
    applied = "[compositor] reload-config: layout.masterStack.ratio 0.55 → 0.7"
    follow_log = follow.succeed("journalctl -t compositor --no-pager -o cat").splitlines()
    assert applied in follow_log, follow_log
    follow.log("follow: compositor: " + applied)

    # The post-rebuild oneshot: its reload's reply, served at control.
    seen = len(follow.succeed(apply_journal).splitlines())
    follow.succeed("systemctl start swc-apply-live")
    follow.wait_until_succeeds(f"[ $({apply_journal} | grep -cF '\"type\"') -ge 1 ]", timeout=15)
    replies = [l for l in follow.succeed(apply_journal).splitlines()[seen:] if '"type"' in l or "swcmsg:" in l]
    for l in replies:
        follow.log("follow: swc-apply-live: " + l)
    assert len(replies) == 1, replies
    assert '"type":"ok"' in replies[0] and '"tier":"control"' in replies[0], replies

    # Both units name the socket the grant leaves at control.
    exec_start = follow.succeed("systemctl --machine=testuser@ --user show -p ExecStart swc-watch-config")
    assert "/bin/swcmsg --socket swc-ctl.sock watch-config" in exec_start, exec_start
    script = follow.succeed("cat $(systemctl show -P ExecStart swc-apply-live | grep -o '/nix/store/[^ ;]*-swc-apply-live' | head -1)")
    assert '/bin/swcmsg --socket swc-ctl.sock"' in script and "$SWCMSG reload-config" in script, script
    follow.log("follow: swc-watch-config and swc-apply-live pass --socket swc-ctl.sock")
  '';
}
