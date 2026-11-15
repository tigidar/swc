# Pure Nix packaging of the swc Scala-Native binaries (compositor, swcmsg,
# strut, agentica-ui).
#
# Mill runs *inside* the Nix sandbox, so the store paths are pure and
# `nix build` / `nixos-rebuild` need no `--impure`.
#
# Two-phase build (the standard offline-Mill pattern):
#   1. `millDeps` — a fixed-output derivation that resolves + downloads every
#      Maven/coursier dependency (network allowed, content-addressed by hash).
#   2. `mkBin`    — a normal sandboxed derivation that runs `mill <mod>.nativeLink`
#      offline against that cached dependency tree, then wraps the native binary
#      with autoPatchelfHook + runtime libs.
#
# `jdk` is the toolchain JDK (flake.nix passes pkgs.jdk25). It is a required
# argument, not a default: kyo's macros are loaded by the *compiler* JVM, so
# building against nixpkgs' default openjdk (21) fails. nixpkgs' `mill`
# wrapper unconditionally prepends its own jre to PATH and points JAVA_HOME at
# it, so raising the JDK in the input list alone is NOT enough — `mill` must be
# overridden too. The devShell handles the same trap.
#
# `src` and the three sibling roots are flake inputs: `self` and the
# `swc-ipc`, `pixfont`, `zipper` inputs of flake.nix. In the `path:` form none of
# them is git-filtered, so `buildSource` drops the gitignored build output a
# working tree carries (Mill's `out/`, `result` links, IDE dirs) — the same tree
# the `.#` (git) form sees, and a sibling's Mill run does not rebuild swc.
{ pkgs, src, ipcSrc, pixfontSrc, zipperSrc, jdk }:

let
  inherit (pkgs) lib stdenv;

  millPinned = pkgs.mill.override { jre = jdk; };

  # Native toolchain + FFI libs the Scala-Native link step shells out to via
  # pkg-config/clang (see build.mill: nativeClang / nativeLinkingOptions).
  nativeInputs = [
    millPinned
    jdk
  ] ++ (with pkgs; [
    clang
    pkg-config
    which
  ]);

  ffiInputs = with pkgs; [
    wlroots_0_19
    wayland
    wayland-protocols
    wayland-scanner
    libxkbcommon
    pixman
    libdrm
    mesa
    libinput
    udev
    wasmtime # C API headers (dev) + libwasmtime.so (lib), no .pc
    openssl # scala-native-crypto on strut: headers + libcrypto.pc
  ];

  # Runtime libraries the linked native binary dlopen's / links against; used by
  # autoPatchelfHook to fix up the RUNPATH of the copied binary.
  runtimeInputs = with pkgs; [
    wlroots_0_19 wayland libxkbcommon pixman libdrm mesa libinput udev
    seatd zlib wasmtime.lib
    openssl # libcrypto.so for the strut binary
  ];

  LIBCLANG_PATH = "${pkgs.llvmPackages.libclang.lib}/lib";

  buildOutput = [ "out" ".bsp" ".metals" ".bloop" ".scala-build" ".direnv" ];
  buildSource = name: root: lib.cleanSourceWith {
    inherit name;
    src = root;
    filter = path: type:
      let base = baseNameOf path; in
      !(builtins.elem base buildOutput || lib.hasPrefix "result" base && type == "symlink");
  };
  srcClean = buildSource "source" src;

  # The IPC protocol lives in the sibling build root swc-ipc; build.mill
  # reads it at moduleDir/../../../swc-ipc: recreate that layout beside the
  # unpacked source. The bitmap-text library pixfont the same way
  # (build.mill reads pixfont/font/src and font/src-native); its 7 MB of test
  # fixtures ride along. The roots come in as flake inputs.
  ipcRoot     = buildSource "swc-ipc-source" ipcSrc;
  pixfontRoot = buildSource "pixfont-source" pixfontSrc;
  zipperRoot  = buildSource "zipper-source" zipperSrc;
  siblingHook = ''
    cp -r ${ipcRoot} $NIX_BUILD_TOP/swc-ipc
    cp -r ${pixfontRoot} $NIX_BUILD_TOP/pixfont
    cp -r ${zipperRoot} $NIX_BUILD_TOP/zipper
    chmod -R u+w $NIX_BUILD_TOP/swc-ipc $NIX_BUILD_TOP/pixfont $NIX_BUILD_TOP/zipper
  '';

  # Read by build.mill's strut.nativeCompileOptions / nativeLinkingOptions
  # (wasmtime ships no pkg-config file). Same names the devShell exports.
  WASMTIME_DEV = "${pkgs.wasmtime.dev}";
  WASMTIME_LIB = "${pkgs.wasmtime.lib}";

  # ── Phase 1: fetch every Mill/coursier dependency (fixed-output) ────────────
  # Network is permitted because the output is content-addressed by outputHash.
  # If the dependency set changes, update outputHash to the value Nix reports.
  #
  # Two standing constraints:
  #
  #   1. Refresh this hash whenever the dependency set changes. Nix resolves
  #      fixed-output derivations by `outputHash` ALONE, ignoring inputs, so a
  #      stale value does not error — it silently resurrects the *previous*
  #      coursier cache, and phase 2 then dies offline with a thoroughly
  #      misleading `UnknownHostException (repo1.maven.org)`.
  #      To refresh: set `outputHash = lib.fakeHash`, `nix build .#`, paste the
  #      hash Nix reports.
  #
  #   2. Every dependency must be resolvable from a PUBLIC repository. The
  #      build is hermetic, and the Nix sandbox has no ~/.ivy2/local (HOME is
  #      /build) — so a locally-published artifact makes this derivation
  #      unbuildable, and granting network does not help because such an
  #      artifact is on no remote at all.
  millDeps = stdenv.mkDerivation {
    pname = "swc-mill-deps";
    version = "0.0.1";
    src = srcClean;
    postUnpack = siblingHook;

    # A *full* nativeLink is run so the coursier cache captures the exact
    # closure both link targets need (the Scala-Native worker classpath is
    # resolved lazily by nativeLink, not by plain compile). We keep only the
    # coursier tree as the fixed output; the built binaries are discarded and
    # rebuilt offline in phase 2 for reproducibility.
    nativeBuildInputs = nativeInputs;
    propagatedBuildInputs = ffiInputs;
    inherit LIBCLANG_PATH WASMTIME_DEV WASMTIME_LIB;

    buildPhase = ''
      runHook preBuild
      export HOME=$TMPDIR
      export COURSIER_CACHE=$TMPDIR/coursier
      export XDG_CACHE_HOME=$TMPDIR/xdg-cache
      export PKG_CONFIG_PATH=${lib.makeSearchPathOutput "dev" "lib/pkgconfig" ffiInputs}
      mill --no-server compositor.nativeLink + swcmsg.nativeLink + strutlib.nativeLink + strut.nativeLink + agentui.nativeLink
      runHook postBuild
    '';

    installPhase = ''
      runHook preInstall
      mkdir -p $out
      cp -r $TMPDIR/coursier $out/coursier
      # Drop the volatile per-run lock/marker files so the cache tree is stable.
      find $out/coursier -name '.structure.lock' -delete 2>/dev/null || true
      find $out/coursier -name '*.lock' -delete 2>/dev/null || true
      runHook postInstall
    '';

    dontFixup = true;
    outputHashMode = "recursive";
    outputHashAlgo = "sha256";
    # The cache is populated by `pkgs.mill`, whose own worker and runtime jars
    # are versioned by the mill release, plus the JDK and the Scala-Native
    # toolchain. The hash holds for the nixpkgs revision in flake.lock
    # (mill 1.3.1). A consumer that makes this flake follow another nixpkgs
    # may need a different value: refresh it as constraint 1 says.
    outputHash = "sha256-HC7JTxrOFPZczT3Sxci4wSp/AyliqDxwvopc6WFnmf4=";
  };

  # ── Phase 2: offline native link of one module, then package the binary ─────
  mkBin = { pname, millModule, binName }:
    stdenv.mkDerivation {
      inherit pname;
      src = srcClean;
      version = "0.0.1";
      postUnpack = siblingHook;

      nativeBuildInputs = nativeInputs ++ [ pkgs.autoPatchelfHook ];
      buildInputs = runtimeInputs;
      # FFI dev headers/libs for the link step's pkg-config queries.
      propagatedBuildInputs = ffiInputs;
      inherit LIBCLANG_PATH WASMTIME_DEV WASMTIME_LIB;

      buildPhase = ''
        runHook preBuild
        export HOME=$TMPDIR
        # Coursier needs to write lock/marker files, so use a writable copy of
        # the read-only store cache from phase 1 (offline: no network here).
        cp -r ${millDeps}/coursier $TMPDIR/coursier
        chmod -R u+w $TMPDIR/coursier
        export COURSIER_CACHE=$TMPDIR/coursier
        export XDG_CACHE_HOME=$TMPDIR/xdg-cache
        export PKG_CONFIG_PATH=${lib.makeSearchPathOutput "dev" "lib/pkgconfig" ffiInputs}
        mill --no-server ${millModule}.nativeLink
        runHook postBuild
      '';

      installPhase = ''
        runHook preInstall
        mkdir -p $out/bin
        cp out/${millModule}/nativeLink.dest/out $out/bin/${binName}
        chmod +x $out/bin/${binName}
        runHook postInstall
      '';
    };

in {
  compositor = mkBin { pname = "scala-compositor"; millModule = "compositor"; binName = "compositor"; };
  swcmsg     = mkBin { pname = "swcmsg";           millModule = "swcmsg";     binName = "swcmsg"; };
  strut      = mkBin { pname = "strut";            millModule = "strut";     binName = "strut"; };
  agentui    = mkBin { pname = "agentica-ui";      millModule = "agentui";   binName = "agentica-ui"; };
}
