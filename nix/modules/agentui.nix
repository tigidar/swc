# swc-vended NixOS module: the agent view as a hardened systemd **user** unit
# (the agentica-window design,
# §Operator decisions round 2, items 1, 3, 4).
#
#   agentica-ui.service     the `agentica-ui` Wayland client; its main pid is
#                           the client pid, and `--pid-file` writes it to
#                           %t/agentica/ui.pid for the scratch slot's claim
#                           (file read at map time)
#   /etc/swc/agentui.json   `defaults` + `overridable`. An admin
#                           locks a key by leaving it out of `overridable`, or
#                           all of them with `overridable = lib.mkForce [ ]`
#
# Lives in this repository for the reason agent.nix does: agentui-unit-vm-test boots the
# unit it ships, and a flake check here cannot import a host configuration.
#
# The compositor runs outside the user manager, so nothing in the manager knows
# when its socket appears. `sessionStart` is the shell fragment a compositor
# launcher splices in before it execs the compositor (the strut sidecar's
# shape). The unit is not `wantedBy` anything: a user manager outlives a
# compositor and can come up without one.
{ config, lib, pkgs, ... }:

let
  cfg = config.modules.swc.agentui;

  jsonFormat = pkgs.formats.json { };

  systemctl = "${pkgs.systemd}/bin/systemctl";
  sleep = "${pkgs.coreutils}/bin/sleep";

  # agent.nix's set, minus what a Wayland client needs: nothing of it stands in
  # the way of a client. `PrivateNetwork` holds (wayland-0 and agent.sock are
  # path sockets), `MemoryDenyWriteExecute` is added (no JIT in a native binary,
  # wl_shm buffers are memfd RW), `ProtectHome=read-only` leaves the wayland-0
  # connect working (a socket inode is not subject to the read-only mount).
  hardening = {
    LimitCORE = 0;
    NoNewPrivileges = true;
    RestrictSUIDSGID = true;
    LockPersonality = true;
    MemoryDenyWriteExecute = true;
    PrivateUsers = true;
    ProtectSystem = "strict";
    ProtectHome = "read-only";
    PrivateTmp = true;
    PrivateDevices = true;
    PrivateNetwork = true;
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
    RestrictAddressFamilies = [ "AF_UNIX" ];
    CapabilityBoundingSet = "";
    AmbientCapabilities = "";
    SystemCallArchitectures = "native";
    SystemCallFilter = [ "@system-service" "~@privileged" ];
    UMask = "0077";
    # Design compositor/ipc-authorization §Threat model, Option C:
    # %t is an empty tmpfs; only %t/agentica (agent.sock, ui.pid) and
    # wayland-0 are bound back. No swc.sock, swc-ctl.sock, or swc-ro.sock
    # (agentui dials none of them). The namespace is rebuilt at every start, so
    # a restarted compositor's new wayland-0 is the one bound. "-": with no
    # display yet the client fails at connect and restarts, as before.
    TemporaryFileSystem = "%t";
    BindPaths = [ "%t/agentica" "-%t/wayland-0" ];
  };
in
{
  options.modules.swc.agentui = {
    enable = lib.mkEnableOption ''
      the agent view (`Super+A`) as the `agentica-ui.service` user unit, started
      with the compositor. Off: no unit and no /etc/swc/agentui.json; `Super+A`
      shows the compositor's "Agentic workflow is not enabled" overlay
    '';

    package = lib.mkOption {
      type = lib.types.package;
      description = "The agent view (`swcPackages.agentui`): `bin/agentica-ui`.";
    };

    user = lib.mkOption {
      type = lib.types.str;
      default = "yoda";
      description = "The only user whose manager runs the unit (ConditionUser=).";
    };

    settings = lib.mkOption {
      default = { };
      description = ''
        The `defaults` of /etc/swc/agentui.json: the layer under the `agentui`
        section of the user's overrides.json. A key the reader does
        not know is ignored with a warning in the unit's journal.
      '';
      type = lib.types.submodule {
        freeformType = jsonFormat.type;
        options = {
          font = lib.mkOption {
            type = lib.types.enum [ "16x32" "8x16" "12x24" ];
            default = "16x32";
            description = "Cell font. `12x24` draws 16x32 until that face is available.";
          };
          sidebarColumns = lib.mkOption {
            type = lib.types.ints.between 0 120;
            default = 18;
            description = "Sidebar width in cells; 0 hides the sidebar.";
          };
          wipeOnLock = lib.mkOption {
            type = lib.types.bool;
            default = true;
            description = "Wipe the window's transcript when the session locks.";
          };
          transcriptLines = lib.mkOption {
            type = lib.types.ints.between 1 2000;
            default = 2000;
            description = "Transcript cap in lines.";
          };
        };
      };
    };

    overridable = lib.mkOption {
      type = lib.types.listOf (lib.types.enum [ "font" "sidebarColumns" "wipeOnLock" "transcriptLines" ]);
      default = [ "font" "sidebarColumns" "wipeOnLock" "transcriptLines" ];
      example = lib.literalExpression "lib.mkForce [ ]";
      description = ''
        The keys a user may set in the `agentui` section of overrides.json. A
        key left out is locked: the reader drops it with a warning.
      '';
    };

    hardening = lib.mkOption {
      type = lib.types.attrs;
      default = { };
      example = { PrivateNetwork = false; };
      description = "Merged over the unit's `serviceConfig`, last.";
    };

    sessionStart = lib.mkOption {
      type = lib.types.lines;
      readOnly = true;
      # `$$` is the launcher shell's pid; its `exec` hands that pid to the
      # compositor, as in the strut sidecar. Wait for the socket, then hand the
      # unit to the user manager. `reset-failed`: a start limit hit in the last
      # session must not refuse this one.
      #
      # No stop at the end: the session's cgroup is gone within 50 ms of the
      # compositor's exit and takes this shell along (agentui-unit-vm-test). The
      # sidecar loses its display and exits 1; the restarts then fail at connect
      # until StartLimitBurst stops the unit or the user manager stops with the
      # last session, whichever comes first.
      default = ''
        (
          comp=$$
          until [ -S "$XDG_RUNTIME_DIR/wayland-0" ]; do
            kill -0 "$comp" 2>/dev/null || exit 0
            ${sleep} 0.2
          done
          ${systemctl} --user reset-failed agentica-ui.service 2>/dev/null
          until ${systemctl} --user start --no-block agentica-ui.service 2>/dev/null; do
            kill -0 "$comp" 2>/dev/null || exit 0
            ${sleep} 1
          done
        ) < /dev/null &
      '';
      description = "Launcher shell fragment: starts the unit once the compositor's socket exists.";
    };
  };

  config = lib.mkIf cfg.enable {
    environment.systemPackages = [ cfg.package ];

    environment.etc."swc/agentui.json".text = builtins.toJSON {
      defaults = cfg.settings;
      overridable = cfg.overridable;
    };

    systemd.user.services.agentica-ui = {
      description = "agentica-ui, the agent view sidecar of swc";
      unitConfig = {
        ConditionUser = cfg.user;
        StartLimitIntervalSec = 10;
        StartLimitBurst = 5;
      };
      environment.WAYLAND_DISPLAY = "wayland-0";
      serviceConfig = hardening // {
        ExecStart = "${cfg.package}/bin/agentica-ui --pid-file %t/agentica/ui.pid";
        Restart = "on-failure";
        RestartSec = 1;
        StandardOutput = "journal";
        StandardError = "journal";
        # Made before the namespace is set up. Preserve: the directory also
        # holds agent.sock and cred.sock, which outlive this unit.
        RuntimeDirectory = "agentica";
        RuntimeDirectoryMode = "0700";
        RuntimeDirectoryPreserve = "yes";
        ReadWritePaths = [ "%t/agentica" "-%E/swc" ];
      } // cfg.hardening;
    };
  };
}
