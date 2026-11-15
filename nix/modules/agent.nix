# swc-vended NixOS module: the agentica processes as hardened,
# socket-activated systemd **user** units (the
# llm-api-key-custody design §1, §4, §6 D2).
#
#   agentica-modeld.socket   %t/agentica/model.sock (0600, dir 0700)
#   agentica-modeld.service  registry, cred.sock, kyo-ai, the `claude -p`
#                            child; the socket on stdin (StandardInput=socket);
#                            network AF_UNIX AF_INET AF_INET6
#   agentica-harness.socket  %t/agentica/agent.sock (0600, dir 0700)
#   agentica-harness.service guest, skills, conversations; the socket as fd 3
#                            (LISTEN_FDS); AF_UNIX only, no netns
#
# modeld starts with the user manager (it binds cred.sock itself); the
# harness starts on the first agent.sock connection.
#
# Lives in this repository (exported as `nixosModules.agent`) and not in
# a host configuration so that
# checks/agent-unit-vm-test.nix boots the same units it ships; the
# host configuration imports it, as it imports `desktopConfig`, and bridges
# `swcConfig` into /etc/swc/config.json plus the session-end wipe.
#
# No key ever enters a unit: `environment` refuses names that look like a
# secret (assertion), the registry is memory-only in modeld, so a stop or a
# crash is a wipe and `Restart=on-failure` restarts an empty registry.
# The user manager needs `PrivateUsers=` for the mount-namespace options
# (ProtectSystem, ProtectHome, PrivateTmp, ProtectProc, ReadWritePaths);
# without it they are skipped (tech/guides/systemd-services).
{ config, lib, pkgs, ... }:

let
  cfg = config.modules.swc.agent;

  uid = config.users.users.${cfg.user}.uid or null;

  # The set both services share. MemoryDenyWriteExecute is absent on purpose:
  # the JVM JIT needs W+X pages (design C5).
  hardening = {
    LimitCORE = 0;
    NoNewPrivileges = true;
    RestrictSUIDSGID = true;
    LockPersonality = true;
    PrivateUsers = true;
    ProtectSystem = "strict";
    ProtectHome = "read-only";
    PrivateTmp = true;
    PrivateDevices = true;
    ProtectProc = "invisible";
    ProcSubset = "pid";
    ProtectKernelTunables = true;
    ProtectKernelModules = true;
    ProtectKernelLogs = true;
    ProtectControlGroups = true;
    ProtectClock = true;
    ProtectHostname = true;
    RestrictNamespaces = true;
    RestrictRealtime = true;
    CapabilityBoundingSet = "";
    AmbientCapabilities = "";
    SystemCallArchitectures = "native";
    SystemCallFilter = [ "@system-service" "~@privileged" ];
    UMask = "0077";
    # Design compositor/ipc-authorization §Threat model "for a
    # sandboxed process: a full sandbox escape", Option C "do not mount the
    # control socket": %t is an empty tmpfs with only %t/agentica bound back,
    # so swc.sock, swc-ctl.sock and swc-ro.sock are not in the namespace, nor
    # the socket a restarted compositor binds at the same path later (an
    # InaccessiblePaths= on the old inode would not cover the new one).
    TemporaryFileSystem = "%t";
    BindPaths = [ "%t/agentica" ];
    # A crash leaves an empty registry, so a restart carries no key.
    Restart = "on-failure";
    RestartSec = 1;
    StandardOutput = "journal";
    StandardError = "journal";
  };

  unitBase = {
    ConditionUser = cfg.user;
    StartLimitBurst = 5;
  };

  socketBase = name: {
    ListenStream = "%t/agentica/${name}";
    SocketMode = "0600";
    DirectoryMode = "0700";
  };

  modeldArgs = lib.optionalString (cfg.mode == "stub") " --model stub";

  looksSecret = n: builtins.match ".*(KEY|TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL).*" (lib.toUpper n) != null;
in
{
  options.modules.swc.agent = {
    enable = lib.mkEnableOption ''
      the agentica harness and model daemon as socket-activated systemd user
      units (agentica-harness.socket/.service, agentica-modeld.socket/.service)
      for `user`. Off: no unit, no socket, no `agent` key in
      /etc/swc/config.json
    '';

    package = lib.mkOption {
      type = lib.types.package;
      description = ''
        The agentica package (its flake's `packages.default`):
        `bin/agentica`, `bin/agentica-cred`, `bin/agentica-modeld`.
      '';
    };

    mode = lib.mkOption {
      type = lib.types.enum [ "stub" "live" ];
      default = "stub";
      description = ''
        `stub`: `serve --model stub` (the in-process StubModel, no guest) and
        modeld `--model stub` (canned replies, no provider, no key).
        `live`: `serve --model live` (replies cross model.sock, the guest
        runs `run_scala_code`) and modeld serving `claude-code` plus the
        registry's api-key connectors. The package's
        `serve --model live` needs `SKILLS_MANIFEST` in `environment`
        (GuestHost.start refuses to start without it).
      '';
    };

    path = lib.mkOption {
      type = lib.types.listOf lib.types.package;
      default = [ ];
      example = lib.literalExpression "[ pkgs.claude-code ]";
      description = ''
        Packages whose `bin` directories go on `agentica-modeld.service`'s
        `PATH` (and no other unit's), ahead of the NixOS unit defaults
        (coreutils, findutils, gnugrep, gnused, systemd). The `claude-code`
        connector runs `claude` from there; without it modeld answers
        `error` `no-claude`. `mode = "live"` with an empty list
        is an evaluation warning.
      '';
    };

    user = lib.mkOption {
      type = lib.types.str;
      default = "yoda";
      description = "The only user whose manager starts the units (ConditionUser=).";
    };

    environment = lib.mkOption {
      type = lib.types.attrsOf lib.types.str;
      default = { };
      example = { SKILLS_WIKI = "/srv/knowledge"; };
      description = ''
        Public values for both services. A name that looks like a secret
        (KEY, TOKEN, SECRET, PASSWORD, CREDENTIAL) fails evaluation: keys
        reach modeld through `agentica-cred add`, never the unit.
      '';
    };

    wipeCommand = lib.mkOption {
      type = lib.types.listOf lib.types.str;
      readOnly = true;
      # A restart is the wipe (the registry is memory-only) and comes back
      # with an empty registry and cred.sock. Not `agentica-cred rm --all`:
      # that is a JVM (~1.5 s to connect), and when the compositor runs it at
      # exit the compositor's cgroup is gone 50 ms later, taking the JVM with
      # it before it reaches cred.sock (agent-unit-vm-test, 2026-11-02).
      # `--no-block` returns once the job is queued in the user manager.
      default = [ "${pkgs.systemd}/bin/systemctl" "--user" "restart" "--no-block" "agentica-modeld.service" ];
      description = "Session end (exit, lock, sleep): empty modeld's registry.";
    };

    swcConfig = lib.mkOption {
      type = lib.types.attrs;
      readOnly = true;
      default = {
        wipeCommand = cfg.wipeCommand;
      } // lib.optionalAttrs (uid != null) {
        socket = "/run/user/${toString uid}/agentica/agent.sock";
      };
      description = ''
        The `agent` object for /etc/swc/config.json. `socket` is
        set when the user's uid is declared; otherwise the compositor's own
        default, $XDG_RUNTIME_DIR/agentica/agent.sock, is the same path.
      '';
    };
  };

  config = lib.mkIf cfg.enable {
    assertions = [{
      assertion = !(lib.any looksSecret (lib.attrNames cfg.environment));
      message = "modules.swc.agent.environment: ${lib.concatStringsSep ", " (lib.filter looksSecret (lib.attrNames cfg.environment))} looks like a secret; keys go through `agentica-cred add`, never a unit.";
    }];

    warnings = lib.optional (cfg.mode == "live" && cfg.path == [ ])
      "modules.swc.agent.path is empty with mode = \"live\": agentica-modeld finds no `claude` on its PATH and the claude-code connector answers no-claude.";

    environment.systemPackages = [ cfg.package ];

    # The harness writes conversations, fragments and learnings; home is
    # otherwise read-only to it, so the directories exist before it starts.
    systemd.user.tmpfiles.users.${cfg.user}.rules = [
      "d %h/.agentic-flow 0700 - - -"
      "d %h/.local/state/agentica 0700 - - -"
    ];

    systemd.user.sockets.agentica-modeld = {
      description = "agentica model daemon socket (model.sock)";
      wantedBy = [ "sockets.target" ];
      unitConfig = { ConditionUser = cfg.user; };
      socketConfig = socketBase "model.sock";
    };

    systemd.user.services.agentica-modeld = {
      description = "agentica model daemon (registry, providers)";
      # Started with the user manager, not only on the first model.sock
      # connection: modeld binds cred.sock itself, so `agentica-cred add`
      # needs it running before any model call. The socket still reaches it
      # on stdin from agentica-modeld.socket.
      wantedBy = [ "default.target" ];
      requires = [ "agentica-modeld.socket" ];
      after = [ "agentica-modeld.socket" ];
      unitConfig = unitBase;
      environment = cfg.environment;
      # `claude` for the claude-code connector; the only change to
      # the unit is its PATH (the hardening below is untouched).
      path = cfg.path;
      serviceConfig = hardening // {
        ExecStart = "${cfg.package}/bin/agentica-modeld --listen-fds${modeldArgs}";
        StandardInput = "socket";
        # cred.sock is bound next to model.sock; `claude -p` keeps its
        # session state under ~/.claude (operator 2026-11-01: that path only).
        ReadWritePaths = [ "%t/agentica" "-%h/.claude" ];
        RestrictAddressFamilies = [ "AF_UNIX" "AF_INET" "AF_INET6" ];
      };
    };

    systemd.user.sockets.agentica-harness = {
      description = "agentica harness socket (agent.sock)";
      wantedBy = [ "sockets.target" ];
      unitConfig = { ConditionUser = cfg.user; };
      socketConfig = socketBase "agent.sock";
    };

    systemd.user.services.agentica-harness = {
      description = "agentica harness (serve --listen-fds)";
      requires = [ "agentica-harness.socket" ];
      after = [ "agentica-harness.socket" "agentica-modeld.socket" ];
      wants = [ "agentica-modeld.socket" ];
      unitConfig = unitBase;
      # The harness's state paths default to cwd-relative ones (`conversations`,
      # `skills/llm-wiki/learnings.jsonl`); a user unit's cwd is the read-only
      # home, where opening the conversation log fails and the connection
      # answers nothing. Pin them inside ReadWritePaths (specifiers expand).
      environment = {
        CONVERSATIONS_DIR = "%h/.agentic-flow/conversations";
        LEARNINGS_LOG = "%h/.local/state/agentica/learnings.jsonl";
        LEARNINGS_REVIEW = "%h/.local/state/agentica/learnings.review.jsonl";
      } // cfg.environment;
      serviceConfig = hardening // {
        WorkingDirectory = "%h/.local/state/agentica";
        ExecStart = "${cfg.package}/bin/agentica serve --listen-fds --model ${cfg.mode}";
        ReadWritePaths = [ "-%h/.agentic-flow" "-%h/.local/state/agentica" ];
        # No network: model.sock and agent.sock are path sockets, which a
        # private network namespace still reaches.
        RestrictAddressFamilies = [ "AF_UNIX" ];
        PrivateNetwork = true;
      };
    };
  };
}
