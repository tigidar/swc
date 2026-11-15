{
  description = "Scala Native Wayland Compositor";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

    # The sibling build roots nix/package.nix copies beside the
    # source (build.mill reads ../swc-ipc, ../pixfont, ../zipper). Inputs, not
    # `builtins.path ../<name>`: a flake's source root ends at its own
    # directory, so a relative read past it cannot evaluate. The lock pins
    # each one to a commit. The Makefile always passes
    # `--override-input <name> path:<dir beside this one>/<name>`
    # (NIX_SIBLINGS): the dev loop builds the sibling working trees,
    # uncommitted edits included.
    swc-ipc = {
      url = "github:tigidar/swc-ipc";
      flake = false;
    };
    pixfont = {
      url = "github:tigidar/pixfont";
      flake = false;
    };
    zipper = {
      url = "github:tigidar/zipper";
      flake = false;
    };
  };

  outputs = { self, nixpkgs, swc-ipc, pixfont, zipper }:
    let
      system = "x86_64-linux";
      pkgs = nixpkgs.legacyPackages.${system};

      # JDK 25, not nixpkgs' default openjdk (21): kyo's macros run on the
      # compiler JVM and need 25.
      jdkPinned = pkgs.jdk25;
    in
    {
      devShells.${system}.default = pkgs.mkShell {
        name = "compositor-dev";

        nativeBuildInputs = with pkgs; [
          # Build tools
          # nixpkgs' `mill` wrapper unconditionally prepends its own jre to
          # PATH and defaults JAVA_HOME to it, so overriding it is mandatory —
          # raising the shell JDK alone leaves Mill on 21.
          (mill.override { jre = jdkPinned; })
          scala-cli
          clang
          pkg-config

          # Scala Native
          jdkPinned
          # wlroots and Wayland
          wlroots_0_19
          wayland
          wayland-protocols
          wayland-scanner
          libxkbcommon
          pixman
          libdrm
          mesa # EGL, GLES
          libinput
          udev

          # Testing tools
          wayland-utils # wayland-info
          wlr-randr
          foot # lightweight terminal
          grim # screenshots
          wlcs
          python3 # checks/session-lock-test.sh (PPM crop, stdlib only)
          socat # checks/agent-test.sh: the agent.sock stand-in

          # WASM plugin host: the wasmtime C API + CLI, and
          # wasm-tools to turn the WAT fixtures into components.
          wasmtime
          wasm-tools

          # scala-native-crypto on the strut module: OpenSSL headers (its C
          # shim includes openssl/x509.h) and libcrypto.
          openssl
        ];

        # The sibling build roots that flake.lock pins. build.mill reads a
        # sibling from the directory beside this repository when one is
        # there, else from these store paths: `nix develop` alone is enough
        # to build with Mill.
        SWC_SIBLING_SWC_IPC = "${swc-ipc}";
        SWC_SIBLING_PIXFONT = "${pixfont}";
        SWC_SIBLING_ZIPPER = "${zipper}";

        # Help clang find system headers
        LIBCLANG_PATH = "${pkgs.llvmPackages.libclang.lib}/lib";

        # wasmtime ships no .pc file: build.mill's strut.nativeLinkingOptions /
        # nativeCompileOptions read these. Headers are in `dev`, the .so in `lib`.
        WASMTIME_DEV = "${pkgs.wasmtime.dev}";
        WASMTIME_LIB = "${pkgs.wasmtime.lib}";

        shellHook = ''
          echo "compositor-dev shell"
          echo "  wlroots: $(pkg-config --modversion wlroots-0.19)"
          echo "  wayland: $(pkg-config --modversion wayland-server)"
          echo "  mill:    $(mill version 2>/dev/null || echo 'available')"
        '';
      };

      checks.${system} = {
        compositor-vm-test = import ./checks/compositor-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        ipc-test = import ./checks/ipc-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        decorations-test = import ./checks/decorations-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        focus-cue-test = import ./checks/focus-cue-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        overrides-test = import ./checks/overrides-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        window-rules-vm-test = import ./checks/window-rules-vm-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        agent-vm-test = import ./checks/agent-vm-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        agentica-window-vm-test = import ./checks/agentica-window-vm-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
          strutPackage = self.packages.${system}.strut;
          agentuiPackage = self.packages.${system}.agentui;
        };
        agentui-unit-vm-test = import ./checks/agentui-unit-vm-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
          agentuiPackage = self.packages.${system}.agentui;
          agentuiModule = self.nixosModules.agentui;
        };
        multi-monitor-test = import ./checks/multi-monitor-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        vt-release-test = import ./checks/vt-release-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        keyboard-test = import ./checks/keyboard-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        keyboard-hotunplug-test = import ./checks/keyboard-hotunplug-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        idle-lock-test = import ./checks/idle-lock-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        keyboard-config-test = import ./checks/keyboard-config-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        cursor-config-test = import ./checks/cursor-config-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        pointer-config-test = import ./checks/pointer-config-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        live-tunables-test = import ./checks/live-tunables-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        security-context-test = import ./checks/security-context-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
        };
        config-validate-test = import ./checks/config-validate-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        ipc-sockets-module-test = import ./checks/ipc-sockets-module-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        strut-test = import ./checks/strut-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
        };
        strut-signal-test = import ./checks/strut-signal-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
        };
        strut-config-packaged-test = import ./checks/strut-config-packaged-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
        };
        super-b-toggle-test = import ./checks/super-b-toggle-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
        };
        strut-pointer-bound-test = import ./checks/strut-pointer-bound-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
        };
        strut-workspace-widget-test = import ./checks/strut-workspace-widget-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        strut-autohide-reveal-test = import ./checks/strut-autohide-reveal-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
        };
        strut-pointer-click-test = import ./checks/strut-pointer-click-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
          swcmsgPackage = self.packages.${system}.swcmsg;
        };
        strut-memory-suffix-rendered-test = import ./checks/strut-memory-suffix-rendered-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
        };
        strut-wasm-spike-packaged-test = import ./checks/strut-wasm-spike-packaged-test.nix {
          inherit pkgs;
          strutPackage = self.packages.${system}.strut;
        };
        strut-procfs-plugin-rendered-test = import ./checks/strut-procfs-plugin-rendered-test.nix {
          inherit pkgs;
          compositorPackage = self.packages.${system}.default;
          strutPackage = self.packages.${system}.strut;
        };
      };

      packages.${system} =
        let
          # Pure Nix build of the Scala-Native binaries: Mill runs *inside* the
          # sandbox, so nothing references an out-of-store absolute path and no
          # consumer needs `--impure`. See nix/package.nix.
          swcPkgs = import ./nix/package.nix {
            inherit pkgs;
            src = self;
            ipcSrc = swc-ipc.outPath;
            pixfontSrc = pixfont.outPath;
            zipperSrc = zipper.outPath;
            # Same JDK the devShell uses. Mandatory: kyo's
            # macros run on the compiler JVM and need 25, not nixpkgs' 21.
            jdk = jdkPinned;
          };
          compositorPkg = swcPkgs.compositor;
          swcmsgPkg = swcPkgs.swcmsg;
          strutPkg = swcPkgs.strut;
          agentuiPkg = swcPkgs.agentui;
        in {
          default = compositorPkg;
          swcmsg = swcmsgPkg;
          strut = strutPkg;
          agentui = agentuiPkg;

          # Interactive VM — boots into the compositor
          vm = import ./vm/interactive.nix {
            inherit pkgs;
            compositorPackage = compositorPkg;
            swcmsgPackage = swcmsgPkg;
          };
        };

      # Convenience app for `nix run .#vm`
      apps.${system}.vm = {
        type = "app";
        program = "${self.packages.${system}.vm}/bin/run-compositor-vm";
      };

      # NixOS module: user-configurable desktop settings surface.
      # Consumers (typically a per-host swc NixOS module) import this and
      # provide `swc.desktop.{package, swcmsgPackage, user}` plus any
      # host-appropriate defaults. See nix/modules/desktop-config.nix.
      nixosModules.desktopConfig = import ./nix/modules/desktop-config.nix;

      # NixOS module: agentica-harness / agentica-modeld as hardened,
      # socket-activated user units; options `modules.swc.agent.*`.
      nixosModules.agent = import ./nix/modules/agent.nix;

      # NixOS module: agentica-ui as a hardened user unit, the agentui defaults
      # and allowlist; options `modules.swc.agentui.*`.
      nixosModules.agentui = import ./nix/modules/agentui.nix;
    };
}
