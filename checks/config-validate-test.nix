{ pkgs, compositorPackage, swcmsgPackage, ... }:

# `nix/modules/desktop-config.nix` builds /etc/swc/config.json through
# `swcmsg check-config`, so a file reload-config's validator rejects fails the
# rebuild instead of the first reload.
#
# Verifies:
#   1. The module with every option set evaluates and the file builds; so does
#      an `agent` with no `socket` (AgentConfig.parse's default socket needs
#      XDG_RUNTIME_DIR, the sandbox has none).
#   2. `agent = { bogus = 1; }` and a guiOverlay with `idle.timeoutSecond`, the
#      two values the option types do not check, fail the build; the log names
#      the key path.
#   3. A VM boots with file (1) and `swcmsg reload-config` replies rc 0.

let
  everyOption = {
    enable        = true;
    package       = compositorPackage;
    swcmsgPackage = swcmsgPackage;
    user          = "testuser";
    # Not connected in the VM, so no `not offered` or `mirror (restart swc)` item.
    outputs."DP-9" = {
      mode      = "1920x1080@60";
      scale     = 1.5;
      transform = "90";
      position  = { x = 0; y = 1080; };
      mirror    = "DP-8";
    };
    keyboard.xkb = { layout = "us"; variant = "intl"; options = "caps:escape"; };
    keyboard.repeat = { rate = 30; delay = 500; };
    pointer = { accelProfile = "flat"; accelSpeed = 0.5; naturalScroll = true; leftHanded = true; };
    touchpad = { tapping = false; naturalScroll = false; disableWhileTyping = false; };
    # The module's default theme (Adwaita) is not on this VM's search path; every reload would fail on it.
    cursor = { theme = "default"; size = 32; };
    idle = { timeoutSeconds = 3600; screenOffTimeoutSec = 3600; };
    startupScreenCycle    = true;
    screenCycleOffSeconds = 1;
    decorations = "on";
    focus = { indicator = "auto"; borderPx = 3; shade = 40; };
    windowRules = [{
      appIdPattern = "^foot$";
      output       = "DP-9";
      workspace    = 2;
      floating     = true;
      follow       = false;
      decorations  = "client";
    }];
    gamma = 0.8;
    layout.masterStack = { ratio = 0.6; count = 2; };
    agent = {
      socket      = "/run/user/1000/agentica/agent.sock";
      command     = [ "agentica" "serve" ];
      env         = { AGENT_LOG = "info"; };
      wipeCommand = [ "agentica-cred" "rm" "--all" ];
    };
    terminal = "foot";
    watchOverrides.enable = true;
    guiOverlay = {
      enable = true;
      path   = builtins.toFile "gui.json" (builtins.toJSON { layout.masterStack.ratio = 0.65; });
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

  fullFile = fileOf everyOption;

  noSocketFile = fileOf (everyOption // {
    agent = { wipeCommand = [ "agentica-cred" "rm" "--all" ]; };
  });

  # testBuildFailure's $out holds the failed build's log and exit code.
  rejected = name: desktop: keyPath:
    let failed = pkgs.testers.testBuildFailure (fileOf desktop);
    in pkgs.runCommand "config-validate-rejects-${name}" { } ''
      cat ${failed}/testBuildFailure.log
      test "$(cat ${failed}/testBuildFailure.exit)" = 1
      grep -F 'swc-config.json' ${failed}/testBuildFailure.log | grep -qF '${keyPath}'
      cp ${failed}/testBuildFailure.log $out
    '';

  rejectedAgent = rejected "agent" (everyOption // { agent = { bogus = 1; }; }) "agent.bogus";

  rejectedOverlay = rejected "overlay" (everyOption // {
    guiOverlay.path = builtins.toFile "gui-bad.json" (builtins.toJSON { idle.timeoutSecond = 5; });
  }) "idle.timeoutSecond";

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

  vmTest = pkgs.testers.runNixOSTest {
    name = "config-validate-vm-test";

    nodes.machine = { ... }: {
      imports = [ ../nix/modules/desktop-config.nix ];

      virtualisation.qemu.options = [
        "-vga" "none"
        "-device" "virtio-gpu-pci"
      ];
      virtualisation.memorySize = 2048;

      hardware.graphics.enable = true;

      environment.systemPackages = [ compositorPackage swcmsgPackage ];

      fonts.packages = [ pkgs.dejavu_fonts ];

      swc.desktop = everyOption;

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
        description = "Scala Compositor";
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
      machine.wait_for_unit("multi-user.target")
      machine.succeed("cmp /etc/swc/config.json ${fullFile}")

      machine.succeed("systemctl start compositor")
      machine.wait_until_succeeds("test -S /run/user/1000/swc.sock", timeout=30)
      # startupScreenCycle: the reload meets the output on again, so it re-applies it.
      machine.wait_until_succeeds(
          "test $(journalctl -t compositor --no-pager -o cat | grep -c 'commit enabled=1') -ge 2", timeout=30)

      rc, out = machine.execute("su - testuser -c '${swcmsg} reload-config'")
      machine.log(f"reload-config rc {rc}: {out}")
      assert rc == 0, out
    '';
  };
in
pkgs.runCommand "config-validate-test" { } ''
  mkdir -p $out
  ln -s ${fullFile} $out/full.json
  ln -s ${noSocketFile} $out/no-socket.json
  ln -s ${rejectedAgent} $out/rejected-agent.log
  ln -s ${rejectedOverlay} $out/rejected-overlay.log
  ln -s ${vmTest} $out/vm
''
