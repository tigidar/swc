{ pkgs, strutPackage, ... }:

# VM gate 7: the *packaged* strut hosts a WIT
# component over the wasmtime C API. checks/wasm-spike-test.sh runs the
# devShell build, whose RUNPATH points into the devShell's store paths; this
# check proves the Nix package's autoPatchelf resolves libwasmtime.so on a
# booted system with no devShell, and that the three exit paths survive.
#
# Oracle: `strut --wasm-spike pure.wasm` exits 0 and prints
# "poll-interval-ms = 1000"; `needs-cli.wasm` exits 2 with an
# "instantiate refused" line naming "wasi:cli/environment@0.2.0";
# `spin.wasm` exits 3.

let
  # The fixtures exactly as `make fixture` builds them (wasm-tools only). The
  # needs-cli WIT's deps/ symlinks into strut/wit, so both travel together.
  # The WAT fixtures are `strut:widget@0.1.0`
  # components, embedded against the frozen snapshot (test-fixtures/wit-0.1.0
  # → strut/wit/frozen), not the live 0.2.0 strut/wit.
  fixtureSrc = pkgs.lib.fileset.toSource {
    root = ../strut;
    fileset = pkgs.lib.fileset.unions [ ../strut/wit ../strut/test-fixtures ];
  };
  fixtures = pkgs.runCommand "strut-wasm-fixtures" {
    nativeBuildInputs = [ pkgs.wasm-tools ];
  } ''
    mkdir -p $out
    cd ${fixtureSrc}
    for f in pure spin; do
      wasm-tools component embed test-fixtures/wit-0.1.0 --world widget-pure test-fixtures/$f.wat -o $TMPDIR/$f.core.wasm
      wasm-tools component new $TMPDIR/$f.core.wasm -o $out/$f.wasm
    done
    wasm-tools component embed test-fixtures/needs-cli-wit --world needs-cli test-fixtures/needs-cli.wat -o $TMPDIR/needs-cli.core.wasm
    wasm-tools component new $TMPDIR/needs-cli.core.wasm -o $out/needs-cli.wasm
  '';
in
pkgs.testers.runNixOSTest {
  name = "strut-wasm-spike-packaged-test";

  nodes.machine = { pkgs, ... }: {
    virtualisation.qemu.options = [ "-vga" "none" ];
    virtualisation.memorySize = 2048;

    environment.systemPackages = [ strutPackage ];

    users.users.testuser = {
      isNormalUser = true;
      uid = 1000;
    };
  };

  testScript = ''
    machine.wait_for_unit("multi-user.target")

    # Runs the installed binary off PATH as testuser, no WAYLAND_DISPLAY.
    def spike(name):
      rc, out = machine.execute(
        f"su - testuser -c 'strut --wasm-spike ${fixtures}/{name}.wasm "
        f"> /tmp/{name}.out 2> /tmp/{name}.err'"
      )
      return (rc,
              machine.succeed(f"cat /tmp/{name}.out"),
              machine.succeed(f"cat /tmp/{name}.err"))

    machine.succeed("ldd $(command -v strut) | grep 'libwasmtime.so => /nix/store/'")

    rc, out, err = spike("pure")
    assert rc == 0, f"pure.wasm: exit {rc}, want 0; stderr: {err}"
    assert "poll-interval-ms = 1000" in out.splitlines(), \
      f"pure.wasm: stdout {out!r} lacks 'poll-interval-ms = 1000'"
    machine.log(f"pure.wasm exit 0 - {out.strip()}")

    rc, out, err = spike("needs-cli")
    assert rc == 2, f"needs-cli.wasm: exit {rc}, want 2; stderr: {err}"
    refused = [l for l in err.splitlines() if "instantiate refused" in l]
    assert any("wasi:cli/environment@0.2.0" in l for l in refused), \
      f"needs-cli.wasm: no 'instantiate refused' line naming wasi:cli/environment@0.2.0; stderr: {err}"
    machine.log(f"needs-cli.wasm exit 2 - {refused[0]}")

    rc, out, err = spike("spin")
    assert rc == 3, f"spin.wasm: exit {rc}, want 3; stderr: {err}"
    machine.log("spin.wasm exit 3")

    machine.log("strut wasm-spike packaged check passed!")
  '';
}
