# swc demo image

A live ISO that runs the whole swc suite from RAM, for testing only: the
compositor, `swcmsg`, the `strut` panel and `agentui`, plus Firefox, Google
Chrome, Neovim and `foot`. Boot it from a USB stick or in a VM.

```
make iso                 # build ./swc-demo.iso
make vm                  # boot it in QEMU (KVM when /dev/kvm exists)
make usb DEV=/dev/sdX    # write it to a stick (asks you to confirm)
make check               # evaluate the image, build nothing
```

`make` builds the swc checkout one directory up (uncommitted edits included).
`make SWC= iso` builds `github:tigidar/swc` instead. Needs Nix with flakes and,
for `make vm`, `qemu-system-x86_64` on `PATH`.

The first build compiles four Scala Native programs; allow time and about
13 GiB of RAM at the peak.

## In the image

- Boot menu: `swc demo` and `swc demo (safe-graphics)` (`nomodeset` + pixman
  renderer, for a GPU whose driver fails). The image copies itself to RAM, so
  you can pull the stick once the desktop is up. Nothing persists.
- Session: swc on tty1 as user `demo` (no password, passwordless `sudo`). In a
  VM the compositor uses the pixman renderer.
- `Super+Return` opens `foot`; `Super+S` shows the key bindings. Start
  `firefox`, `google-chrome-stable` or `nvim` from the terminal.
- Network: wired by DHCP; Wi-Fi with `nmtui`.
- Debug shell: `Ctrl+Alt+F2`.
- Keyboard layout: `demo.keyboardLayout` in `nix/session.nix` (default `us`).

## Files

| File | Role |
| --- | --- |
| `flake.nix` | `packages.x86_64-linux.iso`, `nixosConfigurations.demo` |
| `nix/session.nix` | user, session service, strut sidecar, packages |
| `nix/iso.nix` | hybrid BIOS/EFI ISO, `copytoram`, `safe-graphics` entry |
| `write-usb.sh` | guarded `dd` to a stick |
