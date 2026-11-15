{ pkgs, compositorPackage, swcmsgPackage, agenticaPackage, agentModule, ... }:

# nixosModules.agent (agentica-harness.socket/.service,
# agentica-modeld.socket/.service, user units) with the agentica package in
# `stub` mode (`serve --listen-fds --model stub`, modeld `--model stub`).
# /etc/swc/config.json's
# `agent` is the module's `swcConfig` (the socket path, wipeCommand
# `agentica-cred rm --all`). Checks: both sockets 0600 in a 0700 dir; modeld
# up with the user manager (cred.sock), the harness only on a connection; a `socat` client gets `text` + `done`;
# the compositor's overlay reply through agent.sock; the harness and modeld
# are children of the user manager, not of the compositor; no `*KEY*` in the
# manager or unit environment; `systemd-analyze --user security` <= 4.0 for
# both services; `swcmsg exit` runs the wipe (modeld restarted) and
# `agentica-cred ls` is empty. Inside the harness and modeld
# namespaces `swcmsg spawn` (swc.sock) and `--socket swc-ctl.sock` cannot
# connect and the runtime dir holds no tier socket, also after a compositor
# restart while the harness runs. A stand-in `claude` on
# `modules.swc.agent.path` is on modeld's PATH (its `connectors` row for
# claude-code is available, no `no-claude`) and on no other unit's; node
# `bare`, the same module with `path = [ ]`, still answers `no-claude`, and
# modeld's `systemd-analyze --user security` exposure is not higher with the
# path than without it.

let
  agentSock = "/run/user/1000/agentica/agent.sock";
  modelSock = "/run/user/1000/agentica/model.sock";

  compositorLauncher = pkgs.writeShellScript "start-compositor" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export WLR_RENDERER=pixman
    export WLR_LOG=error
    exec ${compositorPackage}/bin/compositor
  '';

  # Every user-side command: the testuser's runtime dir and manager.
  asUser = pkgs.writeShellScript "as-user" ''
    export XDG_RUNTIME_DIR=/run/user/1000
    export PATH=${pkgs.lib.makeBinPath [ pkgs.systemd pkgs.coreutils pkgs.socat pkgs.gnugrep pkgs.util-linux swcmsgPackage agenticaPackage ]}:$PATH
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

  # A stand-in for `claude` — only the login probe modeld runs
  # (`claude auth status`); no model, no network.
  fakeClaude = pkgs.writeShellScriptBin "claude" ''
    case "$*" in
      "auth status") echo '{"loggedIn": true, "authMethod": "stand-in"}' ;;
      *) echo "stand-in claude: $*" >&2; exit 1 ;;
    esac
  '';

  # modeld's `connectors` answer on model.sock (hello first).
  modeldConnectors = pkgs.writeShellScript "modeld-connectors" ''
    { printf '%s\n' '{"type":"hello","v":1}' '{"type":"connectors","id":7}'; sleep 20; } \
      | timeout 40 socat -t 5 - UNIX-CONNECT:${modelSock} \
      | { while IFS= read -r line; do
            printf '%s\n' "$line"
            case "$line" in *'"type":"connectors"'*|*'"type":"error"'*) exit 0 ;; esac
          done; }
  '';

  # The agent module alone, for `bare` (no compositor): the units only.
  agentNode = path: {
    imports = [ agentModule ];
    virtualisation.memorySize = 1536;
    modules.swc.agent = {
      enable = true;
      package = agenticaPackage;
      mode = "stub";
      user = "testuser";
      inherit path;
    };
    environment.systemPackages = [ pkgs.socat ];
    users.users.testuser = { isNormalUser = true; uid = 1000; linger = true; };
  };

  # One query on agent.sock; stdin stays open long enough for the reply.
  socatQuery = pkgs.writeShellScript "socat-query" ''
    { printf '%s\n' '{"type":"query","id":1,"text":"hello from socat"}'; sleep 60; } \
      | timeout 90 socat -t 5 - UNIX-CONNECT:${agentSock} \
      | { while IFS= read -r line; do
            printf '%s\n' "$line"
            case "$line" in *'"type":"done"'*|*'"type":"error"'*) exit 0 ;; esac
          done; }
  '';

  # Exit 0 when cred.sock answers `ls` and the dummy key is gone.
  registryEmpty = pkgs.writeShellScript "registry-empty" ''
    out=$(agentica-cred ls 2>/dev/null) || exit 1
    ! printf '%s' "$out" | grep -q openai
  '';

  # Pixels of colour $1 ("rr gg bb") on the whole screen.
  colourPixels = pkgs.writeShellScript "colour-pixels" ''
    export PATH=${pkgs.lib.makeBinPath [ pkgs.coreutils pkgs.gnugrep pkgs.grim ]}
    export XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0
    ppm=$(mktemp)
    grim -t ppm "$ppm"
    header=$(head -n 3 "$ppm" | wc -c)
    tail -c +$((header + 1)) "$ppm" | od -An -v -tx1 -w3 | grep -c "^ $1$" || true
    rm -f "$ppm"
  '';
in
pkgs.testers.runNixOSTest {
  name = "agent-unit-vm-test";

  # The same units with `path = [ ]` (the module default).
  nodes.bare = agentNode [ ];

  nodes.machine = { config, pkgs, ... }: {
    imports = [ agentModule ];

    virtualisation.qemu.options = [ "-vga" "none" "-device" "virtio-gpu-pci" ];
    virtualisation.memorySize = 3072;
    virtualisation.cores = 2;

    hardware.graphics.enable = true;

    modules.swc.agent = {
      enable = true;
      package = agenticaPackage;
      mode = "stub";
      user = "testuser";
      path = [ fakeClaude ];
    };

    environment.systemPackages = [ compositorPackage swcmsgPackage pkgs.procps pkgs.socat ];

    environment.etc."swc/config.json".text =
      builtins.toJSON { agent = config.modules.swc.agent.swcConfig; };

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
      extraGroups = [ "video" "input" ];
    };

    security.pam.services.compositor.startSession = true;

    systemd.services.compositor = {
      description = "Scala Compositor";
      wantedBy = [ "multi-user.target" ];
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
    import json, re

    def user(cmd):
        return machine.succeed(f"su testuser -s /bin/sh -c {json.dumps('${asUser} ' + cmd)}")

    def swc_log():
        return machine.succeed("journalctl -t compositor --no-pager -o cat")

    def unit_log(unit):
        return machine.succeed(f"journalctl _SYSTEMD_USER_UNIT={unit} --no-pager -o cat || true")

    def wait_log(needle):
        machine.wait_until_succeeds(
            f"journalctl -t compositor --no-pager -o cat | grep -qF {json.dumps(needle)}", timeout=30)

    def pixels(colour):
        return int(machine.succeed(f"su testuser -s /bin/sh -c '${colourPixels} \"{colour}\"'").strip())

    def active(unit):
        return user(f"systemctl --user is-active {unit} || true").strip()

    start_all()
    machine.wait_for_unit("multi-user.target")
    machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=60)
    machine.wait_for_unit("user@1000.service")
    machine.wait_until_succeeds("test -S ${agentSock} && test -S ${modelSock}", timeout=60)
    wait_log("config: agent socket ${agentSock}")

    # ── sockets 0600 in a 0700 dir; nothing runs before a connection ──────
    print(machine.succeed("stat -c '%a %U %n' /run/user/1000/agentica ${agentSock} ${modelSock}"))
    assert machine.succeed("stat -c %a /run/user/1000/agentica").strip() == "700"
    assert machine.succeed("stat -c %a ${agentSock}").strip() == "600"
    assert machine.succeed("stat -c %a ${modelSock}").strip() == "600"
    assert active("agentica-harness.service") == "inactive", active("agentica-harness.service")
    machine.wait_until_succeeds("test -S /run/user/1000/agentica/cred.sock", timeout=60)
    assert active("agentica-modeld.service") == "active", active("agentica-modeld.service")
    assert machine.succeed("stat -c %a /run/user/1000/agentica/cred.sock").strip() == "600"

    # ── a socat client: text + done ───────────────────────────────────────
    out = user("${socatQuery}")
    print(out)
    lines = [json.loads(l) for l in out.splitlines() if l.strip().startswith("{")]
    types = [l.get("type") for l in lines]
    assert "text" in types and types[-1] == "done", out
    assert active("agentica-harness.service") == "active"
    assert active("agentica-modeld.service") == "active"

    # ── the compositor's overlay reply through the socket path ────────────
    assert pixels("a0 d0 a0") == 0
    r = user("swcmsg chat hello")
    assert '"type":"ok"' in r, r
    wait_log("[agent] connected to ${agentSock}")
    machine.wait_until_succeeds(
        "test $(su testuser -s /bin/sh -c '${colourPixels} \"a0 d0 a0\"') -gt 0", timeout=60)
    log = swc_log()
    assert "[agent] spawned pid" not in log, log

    # ── the harness and modeld run under the user manager, not under swc ──
    mgr = machine.succeed("pgrep -u testuser -x -f '.*systemd --user'").split()[0]
    comp = machine.succeed("pgrep -x compositor").strip()
    for unit in ["agentica-harness", "agentica-modeld"]:
        pid = user(f"systemctl --user show {unit} -p MainPID --value").strip()
        print(machine.succeed(f"ps -o pid,ppid,user,args -p {pid}"))
        assert machine.succeed(f"ps -o user= -p {pid}").strip() == "testuser"
        assert machine.succeed(f"ps -o ppid= -p {pid}").strip() == mgr, (unit, pid, mgr)
    machine.fail(f"pgrep -P {comp} -f agentica")

    # ── No tier socket inside the units' namespaces ───────────────────────
    # Design ipc-authorization §Threat model ("for a sandboxed process: a full
    # sandbox escape"), Option C: the units see %t/agentica and nothing else
    # of the runtime dir, so `spawn` cannot leave the sandbox through swc.sock.
    escaped = "/home/testuser/escaped"

    def in_unit(unit, cmd):
        out = user(f"${inUnit} {unit} '{cmd}'")
        print(f"[{unit}] {cmd}\n{out}")
        return out

    def no_tier_socket(unit):
        out = in_unit(unit, f"touch {escaped}")
        assert "Read-only file system" in out and "rc=1" in out, out
        out = in_unit(unit, f"swcmsg spawn touch {escaped}")
        assert "rc=1" in out and ("cannot connect" in out or "No such file" in out), out
        out = in_unit(unit, "swcmsg --socket swc-ctl.sock switch-workspace 2")
        assert "rc=1" in out and ("cannot connect" in out or "No such file" in out), out
        out = in_unit(unit, "ls -A /run/user/1000")
        assert "rc=0" in out and "agentica" in out, out
        for s in ["swc.sock", "swc-ctl.sock", "swc-ro.sock"]:
            assert s not in out, (unit, s, out)
        assert "agent.sock" in in_unit(unit, "ls -A /run/user/1000/agentica"), unit
        machine.sleep(2)
        machine.fail(f"test -e {escaped}")

    for unit in ["agentica-harness", "agentica-modeld"]:
        no_tier_socket(unit)

    # The compositor unlinks and re-binds its sockets at start-up: a new inode
    # at the same path must not reach a namespace that is already set up.
    harness = user("systemctl --user show agentica-harness -p MainPID --value").strip()
    inode = machine.succeed("stat -c %i /run/user/1000/swc.sock").strip()
    machine.succeed("systemctl restart compositor")
    machine.wait_until_succeeds(
        f"test -S /run/user/1000/swc.sock && [ $(stat -c %i /run/user/1000/swc.sock) != {inode} ]", timeout=60)
    machine.wait_until_succeeds("test -S /run/user/1000/swc-ctl.sock", timeout=30)
    print(machine.succeed("ls -l /run/user/1000"))
    assert user("systemctl --user show agentica-harness -p MainPID --value").strip() == harness, "harness restarted"
    no_tier_socket("agentica-harness")
    # agent.sock still answers the running harness.
    out = user("${socatQuery}")
    assert '"type":"done"' in out, out

    # ── no key in the manager or unit environment ─────────────────────────
    assert user("systemctl --user show-environment | grep -ci key || true").strip() == "0"
    for unit in ["agentica-harness", "agentica-modeld"]:
        env = user(f"systemctl --user show {unit} -p Environment")
        assert "_API_KEY" not in env and "KEY=" not in env.upper(), env

    # ── `path` is modeld's PATH, and no other unit's ──────────────────────
    def on(node, cmd):
        return node.succeed(f"su testuser -s /bin/sh -c {json.dumps('${asUser} ' + cmd)}")

    def claude_row(node):
        out = on(node, "${modeldConnectors}")
        print(out)
        rows = [json.loads(l) for l in out.splitlines() if l.strip().startswith("{")]
        conn = [r for r in rows if r.get("type") == "connectors"]
        assert conn, out
        cc = [i for i in conn[0]["items"] if i["id"] == "claude-code"]
        assert len(cc) == 1, out
        return cc[0]

    def unit_path(node, unit):
        env = on(node, f"systemctl --user show {unit} -p Environment")
        m = re.search(r"PATH=(\S+)", env)
        assert m, env
        return m.group(1)

    modeld_path = unit_path(machine, "agentica-modeld")
    print("modeld PATH:", modeld_path)
    assert "${fakeClaude}/bin" in modeld_path.split(":"), modeld_path
    harness_path = unit_path(machine, "agentica-harness")
    assert "${fakeClaude}" not in harness_path, harness_path
    row = claude_row(machine)
    assert row["available"] is True and row.get("code") != "no-claude", row

    bare.wait_for_unit("user@1000.service")
    bare.wait_until_succeeds("test -S /run/user/1000/agentica/cred.sock", timeout=90)
    assert "${fakeClaude}" not in unit_path(bare, "agentica-modeld")
    row = claude_row(bare)
    assert row["available"] is False and row.get("code") == "no-claude", row

    # ── systemd-analyze --user security <= 4.0 for both services ──────────
    def exposure(node, unit):
        table = on(node, f"systemd-analyze --user security --no-pager {unit} || true")
        print(table)
        m = re.search(r"Overall exposure level for \S+: ([0-9.]+)", table)
        assert m, (unit, table)
        return float(m.group(1))

    for unit in ["agentica-harness.service", "agentica-modeld.service"]:
        e = exposure(machine, unit)
        assert e <= 4.0, (unit, e)
    with_path = exposure(machine, "agentica-modeld.service")
    without_path = exposure(bare, "agentica-modeld.service")
    print(f"modeld exposure: path=[ fakeClaude ] {with_path}, path=[ ] {without_path}")
    assert with_path <= without_path, (with_path, without_path)

    # ── session end: `swcmsg exit` runs agent.wipeCommand ─────────────────
    # A dummy key pushed straight onto cred.sock (the `agentica-cred add`
    # wire: `add <provider>\n<key>\n`), so the wipe has something to remove.
    r = user("printf 'add openai\\nsk-dummy-not-a-key\\n' | socat -t 5 - UNIX-CONNECT:/run/user/1000/agentica/cred.sock")
    print(r)
    assert "openai" in user("agentica-cred ls"), "dummy key not registered"
    assert "sk-dummy" not in user("systemctl --user show-environment")
    assert "sk-dummy" not in user("systemctl --user show agentica-modeld -p Environment")
    before = user("systemctl --user show agentica-modeld -p MainPID --value").strip()
    user("swcmsg exit || true")
    machine.wait_until_fails("pgrep -x compositor", timeout=30)
    # The wipe restarts modeld: a new pid, cred.sock back, the registry empty.
    machine.wait_until_succeeds("su testuser -s /bin/sh -c '${asUser} ${registryEmpty}'", timeout=60)
    ls = user("agentica-cred ls 2>/dev/null; echo rc=$?")
    print(ls)
    assert "openai" not in ls and "rc=0" in ls, ls
    after = user("systemctl --user show agentica-modeld -p MainPID --value").strip()
    assert after not in ("0", before), (before, after)
    print(unit_log("agentica-modeld.service"))
    print(unit_log("agentica-harness.service"))
  '';
}
