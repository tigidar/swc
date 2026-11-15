# SWC desktop configuration module.
#
# This module holds *only* the user-configurable desktop settings a person
# would tweak from a settings widget: outputs, keyboard, pointer, touchpad,
# cursor, idle timeouts, gamma, layout, terminal command. It does not enable
# the compositor, install packages, wire systemd units, or touch the launch
# model — those belong in the consumer (typically a host's swc NixOS module).
#
# Materialisation:
#   1. `/etc/swc/config.json` — a generated JSON file with the full merged
#      settings tree. Read by the compositor at boot and on `reload-config`
#      (`compositor/ConfigFile.scala`). Built through
#      `swcmsg check-config`: a file reload-config's validator
#      rejects fails the rebuild with the validator's line.
#   2. `services.libinput.touchpad.*` — pass-through of touchpad settings to
#      the nixpkgs libinput service, for X11 sessions only: wlroots' own
#      libinput backend does not read `services.libinput.*`. swc applies the
#      same `pointer.*` / `touchpad.*` options itself, from the JSON file
#      (`compositor/InputDevices.scala`).
#   3. `environment.sessionVariables` — env vars (`COMPOSITOR_IDLE_SECONDS`,
#      `COMPOSITOR_SCREEN_OFF_SECONDS`, `COMPOSITOR_TERM`, `XCURSOR_THEME`,
#      `XCURSOR_SIZE`). The compositor reads `idle`, `gamma`,
#      `layout.masterStack` and `terminal` from the JSON file itself
#      (`core.config.LiveSettings`), and `reload-config` applies a
#      change to them live; the first three env vars stay as fallbacks for a
#      compositor started without the file (precedence: env var <
#      /etc/swc/config.json < overrides.json).
#   4. `systemd.services.swc-apply-live` — post-rebuild oneshot that IPCs
#      `reload-config` to a running compositor via `swcmsg`: it re-reads
#      /etc/swc/config.json and overrides.json with the right precedence
#      (overrides.json still wins), applying idle, screen-off,
#      gamma, layout, keyboard, pointer, focus, window rules, `decorations`
#      and output modes (`ConfigFile.reapplyOutput` commits them)
#      in one call. `ipcSockets` and `agentui.command` are
#      the restart-only keys: a reload only warns that they changed.
#   5. `systemd.user.services.swc-watch-config` (`watchOverrides.enable`)
#      — `swcmsg watch-config`: a `reload-config` on every write
#      of overrides.json.
#
# GUI overlay (declared state — promoted from the widget):
#   If `guiOverlay.enable` and the overlay file exists, its contents are
#   merged into the settings tree with normal priority (widget wins over
#   declared defaults). Consumers can `mkForce` a value to lock it against
#   the widget — the policy-gate seam without new machinery. This file is
#   the *promoted* overlay: the widget writes here only on "Import to
#   NixOS" (a polkit-gated action), not on every setting change.
#   The overlay never sets a system-only key (`ipcSockets`, `agent`;
#   `core.config.ConfigOverrides.SystemOnly`): both are dropped from it
#   before the merge, with one build warning each, whether or not the
#   matching option is set.
#
# IPC grants (ADR compositor-adr-0003 decision 6):
#   `swc.desktop.ipcSockets` (socket file → `privileged` | `control` |
#   `observe` | `off`, default null = no key = the three default tiers) is
#   the file's `ipcSockets`, the only place a grant comes from; e.g.
#   `{ "swc.sock" = "control"; }` makes `spawn` unreachable at every socket.
#   The module's own IPC clients (4. and 5. above) follow the grant:
#   they dial the first of swc.sock, swc-ctl.sock, swc-ro.sock
#   that is on at `control` or above (`reload-config` is Control) — swc.sock
#   unless the grant turns it off or lowers it to `observe`. No such socket:
#   neither unit is installed, with one build warning.
#
# Per-user transient overrides (compositor + widget convention, not owned
# here):
#   The compositor also reads `${XDG_CONFIG_HOME:-$HOME/.config}/swc/
#   overrides.json` (`$SWC_OVERRIDES` in tests) at boot and on
#   `reload-config`, and merges it OVER the declared state
#   (`core.config.ConfigOverrides`; the merge is `JsonOverlay.deep`, this
#   module's `recursiveUpdate`). This is the widget's fast-write channel —
#   no rebuild, no polkit — where every setting change is persisted for the
#   next compositor launch. "Import to NixOS" moves the file's contents into
#   guiOverlay (above) and truncates the overrides file. The path is not a
#   NixOS option because XDG paths are per-user runtime values; both
#   compositor and widget use the same convention.
#
# Server-side decorations: `decorations` (`off` | `on`, default
#   `off`). `off` means the xdg-decoration global does not exist; `on` makes
#   swc draw every requesting toplevel's title bar (title, `[app_id]`, close
#   button) — chrome an app cannot spoof. Applied by `reload-config`:
#   `off` → `on` creates the global, `on` → `off` keeps it and
#   answers every window `client_side`. A user may override it in overrides.json; an
#   administrator locks it with `swc.desktop.decorations = lib.mkForce "off"`.
#
# Focus indication: `focus.indicator` (`auto` | `off`, default
#   `auto`), `focus.borderPx` (1..8, default 2), `focus.shade` (0..100,
#   default 30; 0 = none), `focus.colour` (`#rrggbb`, default `#7f1d1d`, a
#   dark red). Window content is never dimmed. A window with a
#   swc-drawn title bar shows focus by its bar: unfocused bars are shaded
#   `shade` percent towards black. A window without one (decorations off,
#   or an app that keeps its own) shows it by a `borderPx` border in
#   `colour` inside the focused window only. When one window is all that is
#   on screen, no cue is drawn. `reload-config` applies a change;
#   the keys are user-overridable through overrides.json.
#
#   Allowlist: only the top-level keys of `settings` below may come from
#   overrides.json. Grant and policy keys (`ipcSockets`) are read from
#   /etc/swc/config.json only; such a key in overrides.json, or any other
#   unknown key, is ignored with one warning naming it. `strut` is strut's
#   section and is ignored by swc without a warning; a writer keeps it by
#   merging its change into the file, never replacing the file. A new key in
#   `settings` fails `ConfigOverridesSpec` until it is classified.
#
#   Ownership: an overrides.json not owned by the compositor's uid, or
#   writable by group or others, is ignored with one warning.
#
# strut's section: strut's settings are the top-level `strut`
#   object of both files — declared defaults in /etc/swc/config.json,
#   the user's in overrides.json — so a user has
#   one settings file. Effective: strut's built-in defaults < /etc/swc's
#   `strut` < overrides.json's `strut` (`JsonOverlay.deep`; `widgets` and
#   `plugins` are arrays and replace as whole lists) < strut's CLI flags,
#   then /etc/strut/policy.json caps it. Contract for swc's reader
#   (`core.config.ConfigOverrides.Foreign`): it ignores the `strut` key
#   without an unknown-key warning, and any swc writer of overrides.json
#   keeps it (`JsonOverlay.deep(file, change)`, never `change` alone). In
#   return strut's popup Apply re-reads overrides.json right before writing,
#   replaces only its `strut` object (sparse: the keys that differ from
#   /etc/swc's), keeps every other key, and renames a temp file over it.
#   Concurrent writers are last-writer-wins on distinct sections.

{ config, lib, pkgs, ... }:

let
  cfg = config.swc.desktop;

  overlayRaw =
    if cfg.guiOverlay.enable && builtins.pathExists cfg.guiOverlay.path
    then builtins.fromJSON (builtins.readFile cfg.guiOverlay.path)
    else { };

  # core.config.ConfigOverrides.SystemOnly. The overlay is the
  # widget's file, so it never sets a grant (`ipcSockets`) or the command swc
  # execs (`agent`), whether or not the matching option is set; a dropped key
  # is one build warning (`warnings` below).
  systemOnlyKeys = [ "ipcSockets" "agent" ];
  overlayDropped = builtins.filter (k: overlayRaw ? ${k}) systemOnlyKeys;
  overlay = builtins.removeAttrs overlayRaw systemOnlyKeys;

  # swc.ipc.Sockets.defaults: the socket files IpcSocketsConfig knows.
  ipcSocketFiles = [ "swc.sock" "swc-ctl.sock" "swc-ro.sock" ];

  # The socket swc-apply-live and swc-watch-config send
  # `reload-config` (Control) on — the first socket file, in the order above,
  # whose tier (swc.ipc.Sockets.defaults under the grant) is on and at least
  # `control`; null when the grant leaves none.
  ipcDefaultTiers = {
    "swc.sock"     = "privileged";
    "swc-ctl.sock" = "control";
    "swc-ro.sock"  = "observe";
  };
  ipcTiers = ipcDefaultTiers // (if cfg.ipcSockets == null then { } else cfg.ipcSockets);
  liveSocket = lib.findFirst
    (f: builtins.elem ipcTiers.${f} [ "privileged" "control" ]) null ipcSocketFiles;
  # swcmsg's own default is swc.sock: no flag there, the units as before.
  liveSocketArgs = lib.optionalString (liveSocket != null && liveSocket != "swc.sock") " --socket ${liveSocket}";

  # The full settings tree the compositor consumes.
  # Declared options provide defaults; overlay wins for keys it sets.
  settings = lib.recursiveUpdate {
    outputs   = cfg.outputs;
    keyboard  = cfg.keyboard;
    pointer   = cfg.pointer;
    touchpad  = cfg.touchpad;
    cursor    = cfg.cursor;
    idle      = cfg.idle;
    gamma     = cfg.gamma;
    layout    = cfg.layout;
    terminal  = cfg.terminal;
    startupScreenCycle    = cfg.startupScreenCycle;
    screenCycleOffSeconds = cfg.screenCycleOffSeconds;
    decorations = cfg.decorations;
    focus       = cfg.focus;
    windowRules = cfg.windowRules;
  } overlay;

  # What /etc/swc/config.json holds: `settings` plus the system-only `agent`
  # and `ipcSockets` (core.config.ConfigOverrides.SystemOnly), from their
  # options only (the overlay's are dropped above); each absent when null,
  # which keeps the compositor's echo backend and Sockets.defaults.
  fileSettings = settings // lib.optionalAttrs (cfg.agent != null) {
    agent = cfg.agent;
  } // lib.optionalAttrs (cfg.ipcSockets != null) {
    ipcSockets = cfg.ipcSockets;
  };

  settingsFormat = pkgs.formats.json { };

  generatedConfig = settingsFormat.generate "swc-config.json" fileSettings;

  # The option types check less than the validator (`agent` is free
  # form, guiOverlay merges any JSON, core.config.ConfigKeys is a hand-kept
  # table), and a rejected system file refuses every reload of the host. No
  # overrides file: that is the user's, not this build's. XDG_RUNTIME_DIR:
  # AgentConfig.parse needs one for an `agent` with neither `socket` nor
  # `command` (modules.swc.agent's swcConfig when the user's uid is not
  # declared); the build sandbox has none.
  validatedConfig = pkgs.runCommand "swc-config.json" { } ''
    export XDG_RUNTIME_DIR=/run/user/0
    ${cfg.swcmsgPackage}/bin/swcmsg check-config ${generatedConfig} /nonexistent/overrides.json
    cp ${generatedConfig} $out
  '';

  # Values used as environment.sessionVariables fallbacks: the
  # compositor reads idle from /etc/swc/config.json itself once it has one;
  # these stay only for a compositor started without the file.
  live = {
    idleTimeoutSeconds       = settings.idle.timeoutSeconds;
    screenOffTimeoutSeconds  = settings.idle.screenOffTimeoutSec;
  };

in {
  options.swc.desktop = {
    enable = lib.mkEnableOption ''
      SWC desktop configuration surface. Generates /etc/swc/config.json,
      wires touchpad settings via libinput, exports the env vars the
      compositor reads today, and installs a post-rebuild oneshot that
      IPCs hot-tunable values to a running compositor
    '';

    package = lib.mkOption {
      type = lib.types.package;
      description = ''
        The compositor package. Used only for reference — the compositor
        itself is not started by this module; the consumer wires the
        systemd unit.
      '';
    };

    swcmsgPackage = lib.mkOption {
      type = lib.types.package;
      description = ''
        The swcmsg IPC client package. Used by swc-apply-live to reach the
        running compositor after nixos-rebuild switch, and at build time to
        validate /etc/swc/config.json (`check-config`).
      '';
    };

    user = lib.mkOption {
      type = lib.types.str;
      description = ''
        The user the compositor runs as. Needed so swc-apply-live reaches
        the right XDG_RUNTIME_DIR/swc.sock.
      '';
    };

    # ─── Outputs ─────────────────────────────────────────────────────────

    outputs = lib.mkOption {
      description = ''
        Per-output configuration keyed by connector name (e.g. "eDP-1",
        "HDMI-A-1"). Absent connectors use wlroots defaults.
      '';
      type = lib.types.attrsOf (lib.types.submodule {
        options = {
          mode = lib.mkOption {
            type = lib.types.nullOr (lib.types.strMatching "^[0-9]+x[0-9]+@[0-9.]+$");
            default = null;
            example = "2560x1440@144";
            description = ''
              Output mode as <width>x<height>@<refresh_hz>. null = wlroots
              picks the preferred mode.
            '';
          };
          scale = lib.mkOption {
            type = lib.types.float;
            default = 1.0;
            example = 1.5;
            description = "Fractional scale factor.";
          };
          transform = lib.mkOption {
            type = lib.types.enum [
              "normal" "90" "180" "270"
              "flipped" "flipped-90" "flipped-180" "flipped-270"
            ];
            default = "normal";
            description = "Rotation / reflection.";
          };
          position = lib.mkOption {
            type = lib.types.nullOr (lib.types.submodule {
              options = {
                x = lib.mkOption { type = lib.types.int; description = "Layout x of the top-left corner."; };
                y = lib.mkOption { type = lib.types.int; description = "Layout y of the top-left corner."; };
              };
            });
            default = null;
            example = { x = 0; y = 1080; };
            description = ''
              Fixed position in the output layout (layout pixels). null =
              wlroots places the output to the right of the others
              (wlr_output_layout_add_auto).
            '';
          };
          mirror = lib.mkOption {
            type = lib.types.nullOr lib.types.str;
            default = null;
            example = "HDMI-A-1";
            description = ''
              Show another connector's content instead of getting workspaces
              of its own. The value is the source connector's name. Unscaled:
              a mirror smaller than its source shows only the source's
              top-left crop. If the source connector is not present, this
              output is placed as a normal output instead (with a logged
              warning) and is not retroactively mirrored if the source
              appears later.
            '';
          };
        };
      });
      default = { };
      example = { "eDP-1" = { scale = 1.5; }; };
    };

    # ─── Keyboard ────────────────────────────────────────────────────────

    keyboard = {
      xkb = {
        layout  = lib.mkOption { type = lib.types.str; default = "us"; description = "XKB layout name. Applied to every physical keyboard as it appears and on reload-config; a layout libxkbcommon rejects is logged and the keyboard keeps its keymap."; };
        variant = lib.mkOption { type = lib.types.str; default = "";   description = "XKB variant. Applied on reload-config."; };
        options = lib.mkOption { type = lib.types.str; default = "";   description = "XKB options string (comma-separated). Applied on reload-config."; };
      };
      repeat = {
        rate  = lib.mkOption { type = lib.types.ints.positive; default = 25;  description = "Keys per second (swc clamps to 1..100). Applied on reload-config."; };
        delay = lib.mkOption { type = lib.types.ints.positive; default = 600; description = "Milliseconds before first repeat (swc clamps to 100..5000). Applied on reload-config."; };
      };
    };

    # ─── Pointer ─────────────────────────────────────────────────────────

    pointer = {
      accelProfile = lib.mkOption {
        type = lib.types.enum [ "adaptive" "flat" ];
        default = "adaptive";
        description = "libinput acceleration profile. Applied on reload-config.";
      };
      accelSpeed = lib.mkOption {
        type = lib.types.numbers.between (-1.0) 1.0;
        default = 0.0;
        description = "libinput speed offset in [-1.0, 1.0]. Applied on reload-config.";
      };
      naturalScroll = lib.mkOption { type = lib.types.bool; default = false; description = "Reverse scroll direction. Applied on reload-config."; };
      leftHanded    = lib.mkOption { type = lib.types.bool; default = false; description = "Swap left and right buttons. Applied on reload-config."; };
    };

    # ─── Touchpad ────────────────────────────────────────────────────────

    touchpad = {
      tapping             = lib.mkOption { type = lib.types.bool; default = true; description = "Tap-to-click. Applied on reload-config."; };
      naturalScroll       = lib.mkOption { type = lib.types.bool; default = true; description = "Reverse scroll direction. Applied on reload-config."; };
      disableWhileTyping  = lib.mkOption { type = lib.types.bool; default = true; description = "Ignore touchpad while typing. Applied on reload-config."; };
    };

    # ─── Cursor ──────────────────────────────────────────────────────────

    cursor = {
      theme = lib.mkOption { type = lib.types.str;              default = "Adwaita"; description = "XCursor theme name (swc's own cursor, and `XCURSOR_THEME` for what it spawns). Applied on reload-config."; };
      size  = lib.mkOption { type = lib.types.ints.positive;    default = 24;        description = "XCursor size in pixels (swc clamps to 8..256). Applied on reload-config."; };
    };

    # ─── Idle & DPMS ─────────────────────────────────────────────────────

    idle = {
      timeoutSeconds = lib.mkOption {
        type = lib.types.ints.unsigned;
        default = 0;
        description = ''
          Seconds of input inactivity before idle auto-lock. 0 disables.
          Runtime-tunable via `swcmsg set-idle-timeout`.
        '';
      };
      screenOffTimeoutSec = lib.mkOption {
        type = lib.types.ints.unsigned;
        default = 420;
        description = ''
          Seconds of input inactivity before DPMS screen-off. 0 disables.
          Runtime-tunable via `swcmsg set-screen-off-timeout`.
        '';
      };
    };

    # ─── Screen cycle ────────────────────────────────────────────────────

    startupScreenCycle = lib.mkOption {
      type = lib.types.bool;
      default = false;
      description = ''
        Once every output is up at start-up, commit all of them off, wait
        `screenCycleOffSeconds`, and commit them on again. Lights an HDMI
        sink that stays dark after bring-up (beast's HDMI-A-1 under
        nouveau). `swcmsg screen-cycle [seconds]` runs the same cycle by hand.
      '';
    };
    screenCycleOffSeconds = lib.mkOption {
      type = lib.types.ints.unsigned;
      default = 3;
      description = ''
        Seconds the outputs stay off in a screen cycle (the start-up one,
        and `swcmsg screen-cycle` without an argument).
      '';
    };

    # ─── Server-side decorations ────────────────────────────────────────

    decorations = lib.mkOption {
      type = lib.types.enum [ "off" "on" ];
      default = "off";
      description = ''
        `on`: swc creates the `zxdg_decoration_manager_v1` global and draws
        a title bar (title, `[app_id]`, close button) above every toplevel
        that asks for decorations — always server-side, a `client_side`
        request is overridden. An app cannot draw over it, so it cannot fake
        another app's window chrome. `off` (default): the global is not
        created at all; every app keeps its own (client-side) decorations.
        Applied by `reload-config`: `off` → `on` creates the
        global (windows that bind it from then on get bars); `on` → `off`
        keeps the global (wlroots cannot destroy it) and answers every
        existing and future window `client_side`, dropping the bars.
        User-overridable through overrides.json; lock it with
        `lib.mkForce`.
      '';
    };

    # ─── Focus indication ───────────────────────────────────────────────

    focus = {
      indicator = lib.mkOption {
        type = lib.types.enum [ "auto" "off" ];
        default = "auto";
        description = ''
          `auto`: unfocused windows with a swc-drawn title bar get a slightly
          shaded bar; the focused window without one gets a thin border.
          `off`: no focus cue at all. Window content is never dimmed.
        '';
      };
      borderPx = lib.mkOption {
        type = lib.types.ints.between 1 8;
        default = 2;
        description = "Width of the focused window's border, drawn inside the window.";
      };
      shade = lib.mkOption {
        type = lib.types.ints.between 0 100;
        default = 30;
        description = "Percent towards black of an unfocused title bar's colours; 0 = no shade.";
      };
      colour = lib.mkOption {
        type = lib.types.strMatching "#[0-9a-fA-F]{6}";
        default = "#7f1d1d";
        description = "Colour of the focused window's border, `#rrggbb`. Default a dark red.";
      };
    };

    # ─── Window rules ───────────────────────────────────────────────────

    windowRules = lib.mkOption {
      description = ''
        Rules checked in order at map time (first match wins): which output
        and workspace a window with a matching app id lands on, whether it
        starts floating, and whether swc switches the target output to its
        workspace and focuses it (`follow`) instead of mapping it hidden.
        `follow` is a focus-stealing primitive bounded to map time, for the
        app id the user listed.
      '';
      type = lib.types.listOf (lib.types.submodule {
        options = {
          appIdPattern = lib.mkOption {
            type = lib.types.str;
            example = "^agentica$";
            description = "Regex matched against the window's app id (anchor it to avoid prefix matches).";
          };
          output = lib.mkOption {
            type = lib.types.nullOr lib.types.str;
            default = null;
            description = "Assign the window to this output (by connector name) instead of the one it mapped on.";
          };
          workspace = lib.mkOption {
            type = lib.types.nullOr (lib.types.ints.between 1 9);
            default = null;
            description = "Assign the window to this workspace (1-9) on the target output.";
          };
          floating = lib.mkOption {
            type = lib.types.nullOr lib.types.bool;
            default = null;
            description = "Set the window's floating state.";
          };
          follow = lib.mkOption {
            type = lib.types.nullOr lib.types.bool;
            default = null;
            description = ''
              If true and the target workspace is not active on the target
              output, switch that output to it on map and focus the window,
              instead of mapping it hidden.
            '';
          };
          decorations = lib.mkOption {
            type = lib.types.nullOr (lib.types.enum [ "server" "client" ]);
            default = null;
            description = ''
              Under `decorations = "on"`: `"client"` lets a matching window
              draw its own decorations (no swc title bar; the focus border
              instead), `"server"` keeps swc's bar. Decided at the window's
              initial commit (an app id set after it re-decides once), not
              at map. The first matching rule that sets it wins; none →
              server. Ignored, with one log line, under `"off"`.
            '';
          };
        };
      });
      default = [ ];
      example = [{ appIdPattern = "^agentica$"; workspace = 2; follow = true; }];
    };

    # ─── Gamma ───────────────────────────────────────────────────────────

    gamma = lib.mkOption {
      type = lib.types.numbers.between 0.1 1.0;
      default = 1.0;
      description = ''
        Gamma factor from 0.1 (very dim) to 1.0 (full brightness).
        Runtime-tunable via `swcmsg gamma set`.
      '';
    };

    # ─── Layout (master-stack tiling) ────────────────────────────────────

    layout.masterStack = {
      ratio = lib.mkOption {
        type = lib.types.numbers.between 0.1 0.9;
        default = 0.55;
        description = ''
          Fraction of the workspace width used by the master column.
          Runtime-tunable via `swcmsg layout-set-master-ratio`.
        '';
      };
      count = lib.mkOption {
        type = lib.types.ints.positive;
        default = 1;
        description = ''
          Number of windows in the master column.
          Runtime-tunable via `swcmsg layout-set-master-count`.
        '';
      };
    };

    # ─── Agent ──────────────────────────────────────────────────────────

    agent = lib.mkOption {
      type = lib.types.nullOr lib.types.attrs;
      default = null;
      example = { socket = "/run/user/1000/agentica/agent.sock"; };
      description = ''
        The `agent` object of /etc/swc/config.json (`core.chat.AgentConfig`:
        `socket`, `command`, `env`, `wipeCommand`). null (default): no key,
        the chat overlay keeps the echo. Set by `modules.swc.agent`
        (nix/modules/agent.nix) through the infra swc module.
      '';
    };

    # ─── IPC socket grants ──────────────────────────────────────────────

    ipcSockets = lib.mkOption {
      type = lib.types.nullOr (lib.types.attrsOf
        (lib.types.enum [ "privileged" "control" "observe" "off" ]));
      default = null;
      example = { "swc.sock" = "control"; };
      description = ''
        The `ipcSockets` object of /etc/swc/config.json
        (`core.ipc.IpcSocketsConfig`): socket file name (`swc.sock`,
        `swc-ctl.sock`, `swc-ro.sock`) to tier, `"off"` = no such socket.
        A socket not named keeps its default tier. null (default): no key,
        `swc.ipc.Sockets.defaults`. `{ "swc.sock" = "control"; }` (or
        `"off"`) makes `spawn` unreachable at every socket. Read at start-up
        only: a change needs a restart of swc.
      '';
    };

    # ─── Terminal command ────────────────────────────────────────────────

    terminal = lib.mkOption {
      type = lib.types.str;
      default = "foot";
      example = "/etc/profiles/per-user/yoda/bin/alacritty";
      description = ''
        Command spawned on Super+Return. Consumers should override with
        an absolute path or a wrapper script.
      '';
    };

    # ─── overrides.json watcher ──────────────────────────────────────────

    watchOverrides.enable = lib.mkOption {
      type = lib.types.bool;
      default = false;
      description = ''
        Run `swcmsg watch-config` as a user service (`swc-watch-config`):
        it watches the user's overrides.json (`$SWC_OVERRIDES`, else
        `$XDG_CONFIG_HOME/swc/overrides.json`) and sends `reload-config` on
        every completed write, so the settings widget's writes then apply
        live without a manual reload.
      '';
    };

    # ─── GUI overlay ─────────────────────────────────────────────────────

    guiOverlay = {
      enable = lib.mkOption {
        type = lib.types.bool;
        default = true;
        description = ''
          If true and the overlay file exists, merge its contents into the
          settings tree with normal priority (widget wins over declared
          defaults for keys it sets).
        '';
      };
      path = lib.mkOption {
        type = lib.types.path;
        default = "/var/lib/swc/gui.json";
        description = ''
          Path to the widget-written JSON overlay file. Absent = declared
          defaults only.
        '';
      };
    };

    # ─── Read-only computed output ───────────────────────────────────────

    configFilePath = lib.mkOption {
      type = lib.types.str;
      readOnly = true;
      default = "/etc/swc/config.json";
      description = ''
        Path of the generated boot-time config file. The compositor reads
        it at start-up and on `reload-config`.
      '';
    };
  };

  config = lib.mkIf cfg.enable {

    # ─── System-only keys ────────────────────────────────────────────────

    assertions = [{
      assertion = cfg.ipcSockets == null
        || lib.all (k: builtins.elem k ipcSocketFiles) (builtins.attrNames cfg.ipcSockets);
      message = "swc.desktop.ipcSockets: unknown socket file(s) "
        + lib.concatStringsSep ", " (lib.subtractLists ipcSocketFiles
            (builtins.attrNames (if cfg.ipcSockets == null then { } else cfg.ipcSockets)))
        + "; known: " + lib.concatStringsSep ", " ipcSocketFiles;
    }];

    warnings = map (k:
      "swc.desktop.guiOverlay: ${toString cfg.guiOverlay.path} sets `${k}`, which is read from swc.desktop.${k} only; dropped"
    ) overlayDropped
    ++ lib.optional (liveSocket == null)
      "swc.desktop.ipcSockets: no socket is on at `control` or above, so nothing can send `reload-config`; swc-apply-live and swc-watch-config are not installed";

    # ─── Generated boot-time config file ─────────────────────────────────
    #
    # Contract with the compositor: this is the JSON schema the
    # compositor's readers consume at boot and on `reload-config`
    # (`compositor/ConfigFile.scala`). `idle`, `gamma`, `layout.masterStack`
    # and `terminal` are read too and win over the env vars below,
    # which stay as fallbacks.

    environment.etc."swc/config.json".source = validatedConfig;

    # ─── Env vars: fallbacks under the file's keys ───────────────────────

    environment.sessionVariables = {
      COMPOSITOR_IDLE_SECONDS       = toString live.idleTimeoutSeconds;
      COMPOSITOR_SCREEN_OFF_SECONDS = toString live.screenOffTimeoutSeconds;
      COMPOSITOR_TERM               = settings.terminal;
      XCURSOR_THEME                 = settings.cursor.theme;
      XCURSOR_SIZE                  = toString settings.cursor.size;
    };

    # ─── libinput touchpad pass-through (X11 only; swc applies the JSON
    # itself) ───────────────────────────────────────────────────────────

    services.libinput.enable = true;
    services.libinput.touchpad = {
      tapping            = settings.touchpad.tapping;
      naturalScrolling   = settings.touchpad.naturalScroll;
      disableWhileTyping = settings.touchpad.disableWhileTyping;
    };

    # ─── Post-rebuild hot-apply oneshot ──────────────────────────────────
    #
    # After `nixos-rebuild switch`, tell a running compositor to re-read its
    # config instead of pushing the system's own values over IPC: a
    # `reload-config` re-reads /etc/swc/config.json and overrides.json with
    # overrides.json still taking precedence, applying idle,
    # screen-off, gamma, layout, keyboard, pointer, focus, window rules,
    # output modes and `decorations` in one call — never
    # overwriting the user's overrides.json live keys with the system's.
    # `|| true` swallows the "compositor not running" case (fresh boot
    # before graphical.target, or between exits under the idleLock model)
    # and also a rejected file: reload-config's `err` line still lands in
    # the unit's journal either way. The system file passed `check-config` at
    # build time, so a rejection here is about the user's
    # overrides.json, which must not fail a rebuild.
    # Sent on `liveSocket` (`--socket` in `$SWCMSG`, unquoted on
    # purpose; none when it is swc.sock); not installed when the grant leaves
    # no socket that can run `reload-config`.

    systemd.services.swc-apply-live = lib.mkIf (liveSocket != null) {
      description = "Apply hot-tunable SWC settings to the running compositor after rebuild.";
      wantedBy = [ "multi-user.target" ];
      after    = [ "multi-user.target" ];
      serviceConfig = {
        Type = "oneshot";
        User = cfg.user;
        RemainAfterExit = false;
        ExecStart = pkgs.writeShellScript "swc-apply-live" ''
          uid=$(id -u)
          export XDG_RUNTIME_DIR=/run/user/$uid
          SWCMSG="${cfg.swcmsgPackage}/bin/swcmsg${liveSocketArgs}"
          $SWCMSG reload-config || true
        '';
      };
    };

    # ─── overrides.json watcher (design Option B2) ───────────────────────
    #
    # A user service, so `$HOME` / `$XDG_RUNTIME_DIR` are the user's: the
    # compositor never watches files, the watcher turns each write of
    # overrides.json into one `reload-config`. A compositor that is not
    # running yet is logged and the watch continues.

    systemd.user.services.swc-watch-config = lib.mkIf (cfg.watchOverrides.enable && liveSocket != null) {
      description = "Apply each write of the SWC overrides.json live (swcmsg watch-config).";
      wantedBy = [ "default.target" ];
      serviceConfig = {
        ExecStart = "${cfg.swcmsgPackage}/bin/swcmsg${liveSocketArgs} watch-config";
        Restart = "on-failure";
      };
    };
  };
}
