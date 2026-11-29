{ config, lib, pkgs, swcPkgs, ... }:
# The demo session: swc on tty1 as the user `demo`, the strut panel beside it,
# foot as the terminal (Super+Return), and Firefox, Google Chrome and Neovim
# installed. Nothing here is hardened: the image is for testing swc only.
let
  cfg = config.demo;

  # strut runs as a sidecar for the lifetime of the compositor: wait for the
  # Wayland socket, restart after a crash.
  strutSidecar = ''
    (
      comp=$$
      while kill -0 "$comp" 2>/dev/null; do
        if [ -S "$XDG_RUNTIME_DIR/wayland-0" ]; then
          WAYLAND_DISPLAY=wayland-0 ${pkgs.systemd}/bin/systemd-cat -t strut ${swcPkgs.strut}/bin/strut
        fi
        ${pkgs.coreutils}/bin/sleep 1
      done
    ) < /dev/null &
  '';

  session = pkgs.writeShellScript "demo-session" ''
    export XDG_RUNTIME_DIR=/run/user/$(id -u)
    export XDG_SESSION_TYPE=wayland
    export XDG_CURRENT_DESKTOP=swc
    export COMPOSITOR_TERM=${pkgs.foot}/bin/foot
    export COMPOSITOR_AUTOSTART=1
    export WLR_LOG=error
    # Chrome and Firefox: native Wayland.
    export NIXOS_OZONE_WL=1
    export MOZ_ENABLE_WAYLAND=1
    # A virtual GPU has no GL: software rendering, no hardware cursor plane.
    if ${pkgs.systemd}/bin/systemd-detect-virt --quiet; then
      export WLR_RENDERER=pixman
      export WLR_NO_HARDWARE_CURSORS=1
    fi
    # Per boot entry (safe-graphics sets WLR_RENDERER=pixman).
    if [ -r /etc/swc-demo/session.env ]; then
      set -a; . /etc/swc-demo/session.env; set +a
    fi
    ${strutSidecar}
    exec ${pkgs.systemd}/bin/systemd-cat -t swc --level-prefix=false --stderr-priority=warning ${swcPkgs.compositor}/bin/compositor
  '';
in
{
  options.demo = {
    sessionEnv = lib.mkOption {
      type = lib.types.attrsOf lib.types.str;
      default = { };
      description = "Extra environment of the compositor, written to /etc/swc-demo/session.env.";
    };
    keyboardLayout = lib.mkOption {
      type = lib.types.str;
      default = "us";
      example = "no";
      description = "XKB layout of every keyboard (swc.desktop.keyboard.xkb.layout).";
    };
  };

  config = {
    system.stateVersion = "26.05";
    networking.hostName = "swc-demo";

    # Chrome is unfree. The permission is in the base: set only inside a
    # specialisation it does not reach the package set.
    nixpkgs.config.allowUnfreePredicate = pkg: builtins.elem (lib.getName pkg) [ "google-chrome" ];

    environment.etc."swc-demo/session.env".text =
      lib.concatStrings (lib.mapAttrsToList (k: v: "${k}=${lib.escapeShellArg v}\n") cfg.sessionEnv);

    # --- user ----------------------------------------------------------------
    # No password, passwordless sudo: a throw-away test system, not a desktop.
    users.users.demo = {
      isNormalUser = true;
      uid = 1000;
      hashedPassword = "";
      extraGroups = [ "wheel" "video" "render" "input" "audio" "networkmanager" ];
    };
    security.sudo.wheelNeedsPassword = false;
    users.users.root.hashedPassword = "!";
    # Debug shells: tty2..tty6 log in as `demo` (Ctrl+Alt+F2).
    services.getty.autologinUser = "demo";

    # --- the session ---------------------------------------------------------
    systemd.services.swc-demo-session = {
      description = "swc demo session";
      after = [ "systemd-user-sessions.service" "systemd-udev-settle.service" ];
      conflicts = [ "getty@tty1.service" ];
      wantedBy = [ "graphical.target" ];
      serviceConfig = {
        ExecStart = session;
        User = "demo";
        TTYPath = "/dev/tty1";
        TTYReset = "yes";
        # No TTYVHangup: it breaks logind's VT restore.
        TTYVTDisallocate = "yes";
        StandardInput = "tty-force";
        StandardOutput = "journal";
        StandardError = "journal";
        PAMName = "login";
        Restart = "always";
        RestartSec = "2";
      };
    };
    systemd.targets.graphical.wantedBy = [ "multi-user.target" ];
    systemd.defaultUnit = "graphical.target";

    hardware.graphics.enable = true;
    services.xserver.enable = lib.mkForce false;

    # /etc/swc/config.json, validated at build time by `swcmsg check-config`.
    swc.desktop = {
      enable = true;
      package = swcPkgs.compositor;
      swcmsgPackage = swcPkgs.swcmsg;
      user = "demo";
      keyboard.xkb.layout = cfg.keyboardLayout;
    };

    # --- software ------------------------------------------------------------
    programs.firefox.enable = true;
    environment.systemPackages = [
      swcPkgs.compositor
      swcPkgs.swcmsg
      swcPkgs.strut
      swcPkgs.agentui
      pkgs.google-chrome
      pkgs.neovim
      pkgs.foot
      pkgs.wayland-utils
      pkgs.htop
      pkgs.git
    ];
    environment.variables.EDITOR = "nvim";
    fonts.packages = with pkgs; [ dejavu_fonts liberation_ttf noto-fonts noto-fonts-color-emoji ];

    # --- audio, network ------------------------------------------------------
    security.rtkit.enable = true;
    services.pipewire = {
      enable = true;
      alsa.enable = true;
      pulse.enable = true;
    };
    # Wired: DHCP. Wi-Fi: `nmtui` in a terminal (Super+Return).
    networking.networkmanager.enable = true;
  };
}
