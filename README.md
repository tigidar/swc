# swc — a Wayland compositor in Scala Native

swc is a tiling Wayland compositor for Linux. A **Wayland compositor** is the
program that owns the screens and the input devices, draws the windows of the
applications and decides where they go; on Wayland it is also the window
manager. **Tiling** means that swc places windows side by side to fill the
screen, instead of letting them overlap.

swc is written in Scala 3 and compiled with Scala Native to a native binary:
no JVM runs at run time. That is unusual, because Scala normally runs on the
JVM. For the hardware side swc uses **wlroots** 0.19, the C library that Sway
and other compositors build on. Scala calls it through FFI (foreign function
interface: direct calls from Scala into C).

The repository builds four programs: the compositor, `swcmsg` (a command-line
client that controls it), `strut` (a panel) and `agentica-ui` (the window of
an optional agent view). Inside the compositor, the window manager is a
**pure functional core**: ordinary Scala with no C code, tested on the JVM
without a display. A thin **shell** around it translates between the core and
wlroots.

> ## UNDER CONSTRUCTION
>
> **swc is experimental and not yet released.** Know these limits before you
> invest time. swc supports `x86_64-linux` only and is built with Nix. It has
> no XWayland, so applications that speak only X11 do not run. The key
> bindings are compiled in; the configuration file cannot change them. The
> IPC wire format and the configuration schema can change without notice.

[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE.md)
[![Scala 3](https://img.shields.io/badge/scala-3-red.svg)](https://www.scala-lang.org/)

What you can do with swc today:

- Tile windows in eight layouts on nine workspaces per monitor; make one
  window float, go fullscreen, maximize, minimize or stay on top.
- Set the mode, scale, rotation and position of each monitor, or mirror one
  on another. Lock the screen with a locker such as `swaylock`.
- Query and control the session with JSON over three Unix sockets, each
  limited to a capability tier, with the `swcmsg` client or any script.
- Run `strut`, a panel with workspaces, system readings, a clock and
  sandboxed WebAssembly plugins.
- Configure it with a JSON file, applied without a restart on `Super+Ctrl+R`
  or `swcmsg reload-config`, or with a NixOS module.

## Contents

- [At a glance](#at-a-glance)
- [How it is put together](#how-it-is-put-together)
  - [Functional core, imperative shell](#functional-core-imperative-shell)
  - [The path of one event](#the-path-of-one-event)
  - [Processes and sockets at run time](#processes-and-sockets-at-run-time)
  - [Repositories at build time](#repositories-at-build-time)
- [Install](#install)
  - [Requirements](#requirements)
  - [Try it in a VM](#try-it-in-a-vm)
  - [Build the binaries with Nix](#build-the-binaries-with-nix)
  - [Install on NixOS](#install-on-nixos)
  - [Run headless](#run-headless)
  - [First run](#first-run)
  - [Recovery](#recovery)
- [Use](#use)
  - [Keybindings](#keybindings)
  - [swcmsg](#swcmsg)
  - [Configuration](#configuration)
  - [The panel](#the-panel)
  - [The agent view](#the-agent-view)
  - [Environment variables](#environment-variables)
- [Modules in depth](#modules-in-depth)
  - [core](#core)
  - [compositor](#compositor)
  - [swcmsg and the IPC protocol](#swcmsg-and-the-ipc-protocol)
  - [strutlib](#strutlib)
  - [strut](#strut)
  - [agentui](#agentui)
  - [nix](#nix)
  - [checks and vm](#checks-and-vm)
- [Build from source](#build-from-source)
- [Test](#test)
- [Contribute](#contribute)
  - [Workflow](#workflow)
  - [Where code and tests go](#where-code-and-tests-go)
  - [Recipes](#recipes)
- [Reference](#reference)
  - [Supported Wayland protocols](#supported-wayland-protocols)
  - [Versions](#versions)
  - [Related repositories](#related-repositories)
  - [License](#license)

## At a glance

swc is four programs. Two libraries hold the code they share.

| Part | What it is | Links against | Needed |
|---|---|---|---|
| `compositor` | The compositor itself | `core`; wlroots 0.19, libwayland-server, libxkbcommon, pixman, libinput | yes |
| `swcmsg` | Command-line client of the IPC sockets; also validates config files | `core` | optional; the NixOS module uses it |
| `strut` | A panel: a bar at one screen edge | `strutlib`; wasmtime | optional |
| `agentica-ui` | The agent view window that `Super+A` shows (Mill module `agentui`) | `strutlib` | optional |
| `core` (library) | The window manager as pure Scala: state, layouts, keys, window rules, IPC dispatch, panel logic | the JVM or Scala Native; compiles `swc-ipc`, `pixfont`, `zipper` from source | in every binary |
| `strutlib` (library) | The Wayland-client library under `strut` and `agentica-ui` | `core`; libwayland-client, wayland-cursor, libxkbcommon | in `strut` and `agentica-ui` |

```text
 Wayland clients                         IPC clients
 +--------+ +-------+ +-------------+    +--------+ +---------+ +-------+
 |  apps  | | strut | | agentica-ui |    | swcmsg | | scripts | | strut |
 +--------+ +-------+ +-------------+    +--------+ +---------+ +-------+
     |          |            |               |           |          |
     +----------+------------+               +-----------+----------+
                |                    +-------------+-----+-------+
                |                    |             |             |
            wayland-N            swc.sock    swc-ctl.sock   swc-ro.sock
 +--------------v--------------------v-------------v-------------v-----+
 | compositor  (one process; swc's code runs on one thread)            |
 |  +---------------------------------------------------------------+  |
 |  | shell  compositor/  Scala Native, calls wlroots through FFI   |  |
 |  |   wlroots signal --> event         effect --> wlroots call    |  |
 |  |  +---------------------------------------------------------+  |  |
 |  |  | core  core/  pure Scala 3, no wlroots, tests on the JVM |  |  |
 |  |  | (state, event) --> (new state, list of effects)         |  |  |
 |  |  +---------------------------------------------------------+  |  |
 |  +---------------------------------------------------------------+  |
 |  | wlroots 0.19 (C): backends, renderer, scene graph, protocols  |  |
 |  +---------------------------------------------------------------+  |
 +---------------------------------------------------------------------+
                |                                        |
       DRM/KMS: screens, GPU                 libinput: keyboards, mice
               Linux kernel; seat access through logind
```

From the bottom up: wlroots, linked into the one `compositor` process, drives
the kernel's display interface (DRM/KMS) and the input devices. The shell
turns each wlroots signal into an event for the core and carries out the
effects that the core returns. Applications, `strut` and the agent window are
Wayland clients on the socket `wayland-N` in `$XDG_RUNTIME_DIR`; `swcmsg`,
scripts and `strut` send JSON to the three IPC sockets beside it.

## How it is put together

### Functional core, imperative shell

The **core** (`core/`) is the window manager: windows, focus, workspaces,
layouts, key bindings, window rules, idle and lock policy. It is ordinary
Scala 3 for the JVM and Scala Native, with no wlroots or Wayland code. The
**shell** (`compositor/`) owns every C pointer, receives the wlroots signals
and makes the wlroots calls; it decides nothing about windows.

The core never calls wlroots. It takes the state and an event and returns a
new state and a list of `ShellEffect` values ("focus window 3", "start this
process"); the shell stores the state and runs the effects. So all
window-manager behaviour is tested on the JVM without a display (more than
2,400 tests in about 150 suites), and a change to tiling, focus or keys is
plain Scala in `core/` with its test beside it ([core](#core),
[compositor](#compositor)).

### The path of one event

`Super+J` moves the focus to the next window. This is its full path:

1. wlroots emits the keyboard `key` signal. `onKeyboardKey` in
   `compositor/src/main/scala/compositor/InputDevices.scala` reads the keycode,
   both keysyms (translated and unshifted) and the modifiers into an
   `InputEvent.KeyPress`, and calls
   `EventHandler.run(config, wm)(InputHandler.handleKey(...))`.
2. `run` (`core/src/core/state/EventHandler.scala`) evaluates the pure
   pipeline at once and returns `(newState, effects, result)`.
3. `InputHandler` records activity for the idle timers; `KeyboardHandler`
   emits `SetActiveKeyboard` and asks `KeyActionHandler` for a binding, with
   the translated keysym, then the unshifted one. With no match it emits
   `ForwardKeyToClient`, and the application gets the key.
4. `KeyBindingMap.dispatch` in `core/src/core/input/KeyBinding.scala` ignores
   Caps Lock and Num Lock and finds `Super+J`: `FocusNext`.
5. `KeyActionHandler` applies the lock and agent-view gates and calls
   `WindowActions.cycleFocus(1)`, which updates the workspace's focus model and
   emits `SetKeyboardFocus(id)`. These handlers are in `core/src/core/state/`.
6. In the shell, `commitState` (in `compositor/.../Server.scala`) stores the
   state and notifies IPC subscribers; `executeEffect` (in
   `compositor/src/main/scala/compositor/Effects.scala`) turns
   `SetKeyboardFocus` into `Toplevels.focusWindow`, which activates the window
   and sends it `wl_keyboard.enter`.

With two windows, step 2 returns exactly
`Chunk(SetActiveKeyboard(kb), SetKeyboardFocus(next))`: a JVM test can assert
it. Every callback in the shell runs the same loop:

```text
  wlroots signal or timer
    --> shell: build an InputEvent from the C structs
    --> core:  EventHandler.run(config, state)(pipeline)
               = (new state, effects, result), no I/O
    --> shell: commitState(new state)         --> status to IPC subscribers
    --> shell: effects.foreach(executeEffect) --> wlroots calls, processes
    --> wl_display_run waits for the next signal
```

### Processes and sockets at run time

The compositor is one process, and swc's code in it runs on one thread: every
wlroots callback, timer and IPC read runs in the Wayland event loop
(`wl_display_run`), so nothing needs a lock. (The GPU driver can add worker
threads of its own.) Other programs reach it over Unix sockets in
`$XDG_RUNTIME_DIR`:

| Client | Socket | Purpose |
|---|---|---|
| applications, `strut`, `agentica-ui` | `wayland-N` (named in `WAYLAND_DISPLAY`) | the Wayland protocol: windows, the panel, input |
| `swcmsg` (default), scripts | `swc.sock` | any command |
| `strut` | `swc-ro.sock`, `swc-ctl.sock` | `subscribe` to workspaces and the title; `switch-workspace` on a click |
| `agentica-ui` | `agentica/agent.sock` | the agent backend, a separate project that is not part of this repository |

The three IPC sockets differ only in their **capability tier**:

| Socket | Tier | Allows |
|---|---|---|
| `swc.sock` | Privileged | everything, including `spawn`, `exit`, the idle timeouts, `chat` |
| `swc-ctl.sock` | Control | changes that run no program: workspaces, outputs, layout, gamma, `close-focused`, `screen-cycle`, `agent-toggle`, reload |
| `swc-ro.sock` | Observe | reading state and `subscribe` |

Each socket has mode `0600`; swc closes a connection from another user. The
tiers do not separate processes of the same user: they limit what a client
that holds one socket can do, so a bar on `swc-ro.sock` cannot start
processes. The `ipcSockets` config key changes the grants.

### Repositories at build time

| Repository | What it is | Compiled into `core` from |
|---|---|---|
| [swc](https://github.com/tigidar/swc) | this repository: six Mill modules, Nix packaging, checks | |
| [swc-ipc](https://github.com/tigidar/swc-ipc) | the IPC protocol: commands, replies, JSON codec, capability tiers | `ipc/src` |
| [pixfont](https://github.com/tigidar/pixfont) | bitmap fonts (Spleen 16x32 and 8x16) and a pure glyph blitter | `font/src`, `font/src-native` |
| [zipper](https://github.com/tigidar/zipper) | a tree zipper, the cursor of the agent view's sidebar tree | `zipper/src` |

`build.mill` adds the three source directories to `core`, so they compile
with swc's code and flags. It reads each repository from a clone beside this
one (`../swc-ipc`, `../pixfont`, `../zipper`) when there is one, and else from
the commit that `flake.lock` pins. `flake.nix` takes the three as inputs
(`github:tigidar/<name>`, `flake = false`), so you clone nothing: `nix build`
copies them into the build, and `nix develop` exports their store paths as
`SWC_SIBLING_SWC_IPC`, `SWC_SIBLING_PIXFONT` and `SWC_SIBLING_ZIPPER`
([Build from source](#build-from-source)).

## Install

### Requirements

| Need | Detail |
|---|---|
| CPU and OS | Linux on `x86_64`; the flake defines `x86_64-linux` only |
| Nix | with the `nix-command` and `flakes` features turned on |
| Seat | a systemd-logind session on a virtual terminal (a console login, or a service with `PAMName` and `TTYPath` as in the VM); polkit, or `Ctrl+Alt+F<n>` fails with `Permission denied`; no check uses seatd or a display manager |
| GPU | a DRM/KMS device that wlroots supports; the checks run on QEMU `virtio-gpu` with the software renderer |
| Memory to build | there is no binary cache, so Nix builds on your machine; four links at once can exhaust 13 GiB of RAM, so on a smaller machine add `--max-jobs 1` |
| Tools at run time | `foot` (terminal), `grim` (`Super+P`), `swaylock` with a PAM service (`Super+L`), `wpctl` and `playerctl` (media keys), found on `PATH` |

On another distribution with Nix you can build, run the VM and run headless.
No check runs swc on real hardware, on any distribution: the checks run in
QEMU.

### Try it in a VM

1. Start the VM. The first run builds swc, then QEMU opens a window.

   ```bash
   nix run github:tigidar/swc#vm
   ```

2. swc starts on tty1 as user `user` (password `user`) with three `foot`
   terminals. Click into the QEMU window and follow [First run](#first-run).
   If your desktop still takes the `Super` keys, turn on View > Grab Input
   (`Ctrl+Alt+G`) in the QEMU window.
3. The VM has no panel, no `grim`, no locker and no polkit. So `Super+B`,
   `Super+P`, `Super+L` and `Ctrl+Alt+F<n>` do nothing there.
4. Close the QEMU window to stop the VM. Its disk is `compositor-vm.qcow2` in
   the current directory; delete it for a clean start.

The terminal where you started the VM is its serial console. It shows a
`login:` prompt. Log in as `user` to run commands such as
`swcmsg list-windows`; set `XDG_RUNTIME_DIR=/run/user/1000` first.

### Build the binaries with Nix

One package per program: `default` (`bin/compositor`), `swcmsg`, `strut`,
`agentui` (`bin/agentica-ui`).

```bash
nix build github:tigidar/swc github:tigidar/swc#swcmsg
```

This leaves `result/bin/compositor` and `result-1/bin/swcmsg`; `nix shell`
with the same arguments puts both on `PATH` instead. `nix run` works for
`#swcmsg`, `#strut`, `#agentui` and `#vm`, not for the default package (its
name, `scala-compositor`, differs from its binary). `compositor` reads no
arguments.

### Install on NixOS

`nixosModules.desktopConfig` writes `/etc/swc/config.json` (checked by
`swcmsg check-config` at build time), sets session variables such as
`COMPOSITOR_TERM` and `XCURSOR_THEME`, and adds a service that reloads a
running swc after `nixos-rebuild switch`. It does not start swc. In this
example the login shell on tty1 starts swc, and when swc exits, `login:` comes
back.

1. Add swc to your system flake and import the module:

   ```nix
   {
     inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
     inputs.swc.url = "github:tigidar/swc";
     outputs = { nixpkgs, swc, ... }: {
       nixosConfigurations.myhost = nixpkgs.lib.nixosSystem {
         system = "x86_64-linux";
         specialArgs = { inherit swc; };
         modules =
           [ ./configuration.nix swc.nixosModules.desktopConfig ./swc.nix ];
       };
     };
   }
   ```

   Do not set `swc.inputs.nixpkgs.follows`: the build pins a hash of its
   dependency cache to swc's own nixpkgs revision ([nix](#nix)). The swc
   binaries carry Mesa from that revision, and the GPU drivers come from your
   system's nixpkgs. No check covers a system on another revision. If swc
   cannot create its renderer there, make your system follow swc's revision
   (`inputs.nixpkgs.follows = "swc/nixpkgs";`), or start swc with
   `WLR_RENDERER=pixman`.

2. Write `swc.nix`. Replace `alice` with your user name.

   ```nix
   { pkgs, swc, ... }:
   let
     swcPkgs = swc.packages.${pkgs.stdenv.hostPlatform.system};
     startSwc = pkgs.writeShellScript "start-swc" ''
       export XDG_RUNTIME_DIR=/run/user/$(id -u)
       mkdir -p "$HOME/.local/state"
       exec ${swcPkgs.default}/bin/compositor \
         2> "$HOME/.local/state/swc.log"
     '';
   in
   {
     swc.desktop = {
       enable = true;
       package = swcPkgs.default;
       swcmsgPackage = swcPkgs.swcmsg;
       user = "alice";
       terminal = "${pkgs.foot}/bin/foot";
     };
     hardware.graphics.enable = true;
     security.polkit.enable = true;
     users.users.alice.extraGroups = [ "video" "input" "render" ];
     environment.systemPackages = [
       swcPkgs.default swcPkgs.swcmsg swcPkgs.strut
       pkgs.foot pkgs.grim pkgs.swaylock pkgs.adwaita-icon-theme
     ];
     security.pam.services.swaylock = { };
     environment.loginShellInit = ''
       if [ "$(tty)" = /dev/tty1 ] && [ -z "$WAYLAND_DISPLAY" ]; then
         exec ${startSwc}
       fi
     '';
   }
   ```

3. Switch to the new system, then log out of tty1 (or reboot) and log in on
   tty1. swc starts.

   ```bash
   sudo nixos-rebuild switch --flake .#myhost
   ```

`adwaita-icon-theme` supplies `Adwaita`, the module's default cursor theme.
polkit lets swc switch the virtual terminal on `Ctrl+Alt+F<n>`. The options
`outputs`, `keyboard`, `pointer`, `touchpad`, `cursor`, `idle`, `gamma`,
`layout`, `decorations`, `focus`, `windowRules`, `ipcSockets` and `agent` set
the configuration keys of the same name ([Configuration](#configuration)).
`watchOverrides.enable` adds a user service that reloads swc when
`overrides.json` changes.

### Run headless

With `SWC_HEADLESS_OUTPUTS=N`, swc needs no display and no GPU: it creates N
virtual outputs of 1920x1080 (`HEADLESS-1` and up) with no input devices. The
second line opens a new shell; type the others in it:

```bash
swc=github:tigidar/swc
nix shell $swc $swc#swcmsg nixpkgs#grim nixpkgs#weston
export XDG_RUNTIME_DIR=$(mktemp -d)
SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman compositor &
sleep 1
export WAYLAND_DISPLAY=wayland-0
swcmsg get-status
weston-smoke & weston-flower &
sleep 2
swcmsg list-windows
grim -o HEADLESS-1 shot.png
kill %2 %3
kill %1
rm -r "$XDG_RUNTIME_DIR"
```

`swcmsg list-windows` shows the two demo clients tiled: one at `x` 0, 1056
pixels wide, the other at `x` 1056, 864 pixels wide. `shot.png` is a picture
of the output. `kill %1` stops swc: it handles `SIGTERM` and exits 0.

The two weston clients need no font. A terminal such as `foot` needs a
monospace font on the machine; with no font installed it prints
`failed to match font` and opens no window.

wlroots can also open swc as a window inside an existing Wayland or X11
session, when `WAYLAND_DISPLAY` or `DISPLAY` is set; no check covers that.

### First run

`Super` is the logo key. swc starts with an empty workspace 1 (the VM opens
three terminals). These steps teach the keys of every day:

1. `Super+Return` opens a terminal. Press it twice more: each new window takes
   the left column (the master) and pushes the older ones into the stack.
2. `Super+J` and `Super+K` focus the next and the previous window. A click
   also focuses a window; moving the pointer does not.
3. `Super+2` shows workspace 2 and `Super+1` comes back. `Super+Shift+2` sends
   the focused window to workspace 2.
4. `Super+H` and `Super+Ctrl+L` make the master column narrower and wider.
   `Super+Shift+Space` steps through the eight layouts: `tile`, `tileleft`,
   `tilebottom`, `tiletop`, `fairv`, `fairh`, `max`, `floating`. The master
   keys act only in the four `tile` layouts.
5. `Super+R` opens the launcher. Type part of a program name; `Return` starts
   the best match, `Escape` closes the launcher.
6. `Super+S` opens a terminal titled `SWC Keybindings` with every key. Any key
   closes it.
7. `Super+Shift+C` closes the focused window. `Super+Shift+Q` exits swc; in
   the VM, then close the QEMU window.

swc logs to standard error. In the NixOS example the log is
`~/.local/state/swc.log`.

### Recovery

If the session stops answering:

1. Press `Ctrl+Alt+F2` for a text console and log in. This works while swc
   still handles keys, also when the screen is locked or the launcher is
   open. It needs polkit. If swc itself hangs, log in over SSH instead.
2. Stop swc with `pkill -x compositor`.
3. Press `Ctrl+Alt+F1`. With the NixOS example, tty1 shows `login:` again.

swc handles `SIGTERM`, `SIGINT` and `SIGHUP`: it closes its clients, releases
the virtual terminal and exits.

## Use

### Keybindings

The 94 key bindings are compiled in (`KeyBindingMap.default` in
`core/src/core/input/KeyBinding.scala`); the config file cannot change them.
`Super+S` prints the list from the same table, so it matches the binary.

<details>
<summary>All key bindings (the text that <code>Super+S</code> shows)</summary>

<!-- Generated: HelpText.lines(KeyBindingMap.default.help ++ MouseBinding.help) in core/src/core/input/. -->

```text
SWC Keybindings
===============

GENERAL
  Super+Return                          Open terminal
  Super+Space / Super+R / Super+Escape  Run launcher
  Super+A                               Agent view
  Super+Shift+C                         Close window
  Super+Shift+Q                         Exit compositor
  Super+S                               This help
  Super+P                               Screenshot of the focused output
  Super+L                               Lock the screen
  Super+Ctrl+R                          Reload config
  Super+B                               Toggle panel

WINDOW MODE
  Super+J                               Focus next window
  Super+K                               Focus previous window
  Super+Tab                             Focus previously focused window
  Super+U                               Jump to urgent window
  Super+Shift+J                         Swap with next window
  Super+Shift+K                         Swap with previous window
  Super+Ctrl+Return                     Move to master
  Super+Ctrl+Space                      Toggle floating
  Super+N                               Minimize
  Super+Ctrl+N                          Restore minimized window
  Super+M                               Toggle maximize
  Super+Ctrl+M                          Toggle maximize vertically
  Super+Shift+M                         Toggle maximize horizontally
  Super+T                               Toggle keep on top
  Super+F / Super+F11                   Toggle fullscreen

TILING
  Super+H / Super+Ctrl+H                Master width -
  Super+Ctrl+L                          Master width +
  Super+Shift+H                         More master windows
  Super+Shift+L                         Fewer master windows
  Super+Shift+Space                     Next layout
  Super+Ctrl+Shift+Space                Previous layout

WORKSPACES
  Super+1..9                            Switch workspace
  Super+Shift+1..9                      Move window to workspace
  Super+Ctrl+Shift+1..9                 Move window to workspace and follow
  Super+Left                            Previous workspace
  Super+Right                           Next workspace
  Super+Shift+R                         Last viewed workspace

OUTPUTS
  Super+F1..F5                          Focus output
  Super+Shift+F1..F5                    Move window to output
  Super+Ctrl+J                          Focus next output
  Super+Ctrl+K                          Focus previous output
  Super+O                               Move window to next output

MEDIA KEYS
  XF86MonBrightnessUp                   Display backlight +
  XF86MonBrightnessDown                 Display backlight -
  XF86KbdBrightnessUp                   Keyboard backlight +
  XF86KbdBrightnessDown                 Keyboard backlight -
  XF86AudioRaiseVolume                  Volume +5%
  XF86AudioLowerVolume                  Volume -5%
  XF86AudioMute                         Toggle mute
  XF86AudioMicMute                      Toggle mic mute
  XF86AudioPlay / XF86AudioPause        Play / pause
  XF86AudioNext                         Next track
  XF86AudioPrev                         Previous track
  XF86AudioStop                         Stop playback

GAMMA
  Super+Ctrl+Up                         Gamma +10%
  Super+Ctrl+Down                       Gamma -10%
  Super+Ctrl+0                          Reset gamma

MOUSE
  Super+Left drag                       Move window (makes it floating)
  Super+Right drag                      Resize window (makes it floating)

RECORDING
  wf-recorder -f out.mp4
  wf-recorder --audio -f out.mp4

Press any key to close...
```

</details>

`Ctrl+Alt+F1` to `Ctrl+Alt+F12` switch the virtual terminal (this needs
polkit); they are not in the list.

What the keys start, and their limits:

- `Super+Return` runs the `terminal` key or `COMPOSITOR_TERM`, a program
  without arguments. The help runs `<terminal> -T "SWC Keybindings" -e …`, so
  it needs a terminal that accepts `foot`'s `-T` and `-e`.
- `Super+P` runs `grim -o <output>` on the focused output and saves
  `~/Pictures/Screenshots/<yyyymmdd-HHMMSS>-<output>.png`; it creates the
  directory. `Super+L` runs `swaylock -f -c 000000` or `COMPOSITOR_LOCK_CMD`.
  The media keys run `wpctl` and `playerctl`.
- The display backlight keys write `brightness` of the first of `amdgpu_bl1`,
  `amdgpu_bl0`, `intel_backlight`, `acpi_video0` under `/sys/class/backlight/`.
  The keyboard backlight keys write a fixed list of `*::kbd_backlight` devices
  under `/sys/class/leds/`. The user that runs swc needs write access to
  those files.
- `Super+F1` to `Super+F5` and `Super+Shift+F1` to `Super+Shift+F5` count
  outputs in plug-in order, as `list-outputs` does. `Super+Ctrl+J`,
  `Super+Ctrl+K` and `Super+O` go by position, left to right, then top to
  bottom. The master keys act only in the four `tile` layouts.
- A bound key does not reach the application. While the launcher or the chat
  overlay is open, keys go to it; while the screen is locked, only the media
  keys and `Ctrl+Alt+F<n>` act.
- With server-side title bars (`decorations: on`), drag a title to move the
  window (it becomes floating), double-click it to toggle maximize, and click
  the button at its right end to close the window.

### swcmsg

`swcmsg` sends one command to swc, prints the JSON reply on one line and
exits:

```bash
swcmsg get-status
swcmsg switch-workspace 3
swcmsg --socket swc-ro.sock subscribe
```

Usage: `swcmsg [--socket <file|path>] <command> [args]`. `--socket` comes
first; a name without `/` is a file in `$XDG_RUNTIME_DIR`. The default,
`swc.sock`, allows every command; a script that only reads should use
`swc-ro.sock`. Exit status 1 means an `err` or `denied` reply, a reply that
does not parse, no connection, no reply in 10 seconds, `XDG_RUNTIME_DIR`
unset, or a usage error. `subscribe` waits without a deadline and exits 0
when swc closes the connection. There is no `--help`: an unknown command or a
missing argument prints the usage and exits 1.

| Command | Arguments | Tier | Effect |
|---|---|---|---|
| `list-windows` | | Observe | lists the windows: id, title, app id, geometry |
| `get-focused` | | Observe | prints the id of the focused window |
| `list-outputs` | | Observe | lists the outputs: size, position, workspace, layout |
| `get-focused-output` | | Observe | prints the name of the focused output |
| `get-status` | | Observe | per output: workspaces, focused title, layout; agent view state |
| `subscribe` | | Observe | prints a `status` line now and after each change, and an `alarm` line when a client is refused, until swc closes the connection |
| `close-focused` | | Control | asks the focused window to close |
| `focus-output` | `<index>` | Control | focuses output `index` (from 0, `list-outputs` order) |
| `move-to-output` | `<index>` | Control | moves the focused window to that output |
| `switch-workspace` | `<1-9>` | Control | shows that workspace on the focused output |
| `move-to-workspace` | `<1-9>` | Control | moves the focused window to that workspace |
| `layout set-master-ratio` | `<ratio>` | Control | sets the master column width of the focused output's active workspace, clamped to 0.1–0.9 |
| `layout set-master-count` | `<count>` | Control | sets the number of windows in its master column, at least 1 |
| `gamma set` | `<0.1-1.0>` | Control | sets the gamma factor on every output |
| `gamma reset` | | Control | sets the gamma factor back to 1.0 |
| `screen-cycle` | `[seconds]` | Control | turns the outputs off, and on again after `seconds` (default `screenCycleOffSeconds`) |
| `reload-config` | | Control | re-reads and applies the configuration files |
| `agent-toggle` | | Control | the same as `Super+A` |
| `spawn` | `<program> [args...]` | Privileged | starts the program (`execvp`, no shell) as a process that is not a child of swc |
| `exit` | | Privileged | ends the session: swc exits |
| `set-idle-timeout` | `<seconds>` | Privileged | sets the idle time before swc ends the session; 0 = off |
| `set-screen-off-timeout` | `<seconds>` | Privileged | sets the idle time before the outputs turn off; 0 = off |
| `chat` | `<text...>` | Privileged | opens the chat overlay and submits the text |
| `check-config` | `[system] [overrides]` | none | validates the config files offline, without a compositor ([Configuration](#configuration)) |
| `watch-config` | `[path]` | Control | sends `reload-config` 250 ms after the last write, rename or delete of the overrides file, until `SIGTERM` or `SIGINT` |

`spawn` does not escape its arguments: it puts each one between `"` as raw
JSON. An argument with `"` or `\` can get an `err` reply, be decoded (`\t`
becomes a tab) or be split in two, so spawn a script instead. The reply
formats and the limits are in
[swcmsg and the IPC protocol](#swcmsg-and-the-ipc-protocol).

### Configuration

swc reads two JSON files at start-up and on each `reload-config` (also
`Super+Ctrl+R`). It never writes them.

| File | Path | Written by |
|---|---|---|
| System file | `$SWC_CONFIG`, else `/etc/swc/config.json` | the administrator or the NixOS module |
| Overrides file | `$SWC_OVERRIDES`, else `$XDG_CONFIG_HOME/swc/overrides.json`, else `~/.config/swc/overrides.json` | the user, the panel's settings popup |

The overrides file lies over the system file: objects merge key by key, other
values replace. swc reads it only if it is a regular file owned by the user
that runs swc and not writable by group or others (mode `0600` or `0644`). It
cannot set `ipcSockets` or `agent`. Both files are at most 1 MiB. The `strut`
and `agentui` objects belong to the panel and the agent view. For one key, a
later source wins: built-in default, environment variable, system file,
overrides file.

The two ways to load the files differ:

- At **start-up** swc logs each problem and continues with defaults or
  clamped values. One exception: a system file that cannot be read or is not
  a JSON object turns `swc.sock` off until a restart. Plain `swcmsg` then
  cannot connect; use `--socket swc-ctl.sock`.
- A **reload** is all or nothing. Any problem, also a clamped value or a
  misspelt key, rejects the files and keeps the running configuration. The
  `err` reply names the file and the problem.

`swcmsg check-config` runs the validator of the reload offline, on
`/etc/swc/config.json` and the overrides file (it ignores `$SWC_CONFIG`). It
cannot see what only the hardware shows: a missing mode, a keymap that
libxkbcommon rejects, a cursor theme that is not installed. A reload applies
the files and reports such items in an `err` reply of the form
`<files>: applied; not applied: …`, so `swcmsg` exits 1. The same reply lists
the keys that need a restart.

A system file:

```json
{
  "outputs": {
    "eDP-1":    { "mode": "2560x1440@60", "scale": 1.5 },
    "HDMI-A-1": { "position": { "x": 1707, "y": 0 } }
  },
  "keyboard": { "xkb": { "layout": "us", "options": "caps:escape" } },
  "windowRules": [ { "appIdPattern": "^foot$", "workspace": 2 } ]
}
```

An overrides file holds only what the user changes, for example
`{ "gamma": 0.8 }`. `swcmsg watch-config` applies each save of it at once.

<details>
<summary>All configuration keys</summary>

**live**: a reload applies it. **restart**: read at start-up only; a reload
logs `… changed; restart swc to apply`. For `idle.*`, `gamma`,
`layout.masterStack.*` and `terminal`, a reload changes only the keys that the
files set: a key that you remove keeps its running value until a restart. A
new `layout.masterStack` value reaches only the workspaces that still have
the old one.

| Key | Type and range | Default | Reload |
|---|---|---|---|
| `outputs.<connector>.mode` | `"WxH@Hz"` | preferred mode | live |
| `outputs.<connector>.scale` | number > 0 | `1.0` | live |
| `outputs.<connector>.transform` | `normal` `90` `180` `270` `flipped` `flipped-90` `flipped-180` `flipped-270` | `normal` | live |
| `outputs.<connector>.position` | `{"x": int, "y": int}` | right of the others | live |
| `outputs.<connector>.mirror` | another connector's name | none | restart to add or remove |
| `keyboard.xkb.layout` | string | `us` | live |
| `keyboard.xkb.variant` | string | `""` | live |
| `keyboard.xkb.options` | string | `""` | live |
| `keyboard.repeat.rate` | 1–100 keys per second | `25` | live |
| `keyboard.repeat.delay` | 100–5000 ms | `600` | live |
| `pointer.naturalScroll` | bool | `false` | live |
| `pointer.leftHanded` | bool | device default | live |
| `pointer.accelProfile` | `adaptive` \| `flat` | device default | live |
| `pointer.accelSpeed` | −1.0 to 1.0 | device default | live |
| `touchpad.naturalScroll` | bool | `true` | live |
| `touchpad.tapping` | bool | device default | live |
| `touchpad.disableWhileTyping` | bool | device default | live |
| `cursor.theme` | theme name | `XCURSOR_THEME`, else `default` | live |
| `cursor.size` | 8–256 | `XCURSOR_SIZE`, else `24` | live |
| `idle.timeoutSeconds` | seconds, 0 = off; then swc ends the session | `COMPOSITOR_IDLE_SECONDS`, else `0` | live\* |
| `idle.screenOffTimeoutSec` | seconds, 0 = off | `COMPOSITOR_SCREEN_OFF_SECONDS`, else `420` | live\* |
| `gamma` | 0.1–1.0 | `1.0` | live |
| `layout.masterStack.ratio` | 0.1–0.9 | `0.55` | live |
| `layout.masterStack.count` | integer ≥ 1 | `1` | live |
| `terminal` | program for `Super+Return`, no arguments | `COMPOSITOR_TERM`, else `foot` | live\* |
| `startupScreenCycle` | bool: one screen cycle after start-up | `false` | at start-up |
| `screenCycleOffSeconds` | integer ≥ 0 | `3` | live |
| `decorations` | `off` \| `on` (server-side title bars) | `off` | live |
| `focus.indicator` | `auto` \| `off` | `auto` | live |
| `focus.borderPx` | 1–8 | `2` | live |
| `focus.shade` | 0–100 | `30` | live |
| `focus.colour` | `"#rrggbb"` | `"#7f1d1d"` | live |
| `windowRules[]` | rules, checked in order when a window maps; the first whose `appIdPattern` matches gives `output`, `workspace`, `floating` and `follow`; not re-applied when the app id changes | `[]` | live, at the next map |
| `windowRules[].appIdPattern` | regex, required, searched in the app id; anchor it: `^foot$` | | |
| `windowRules[].output` | connector name; an unknown one is ignored | the window's output | |
| `windowRules[].workspace` | 1–9 | that output's active workspace | |
| `windowRules[].floating` | bool: the window starts floating | `false` | |
| `windowRules[].follow` | bool: switch that output to the workspace and focus the window | `false` | |
| `windowRules[].decorations` | `server` \| `client`: who draws the title bar under `decorations: on`; taken from the first matching rule that has this field | | |
| `ipcSockets` | system file only: `swc.sock`, `swc-ctl.sock`, `swc-ro.sock` each to `privileged`, `control`, `observe` or `off` | the tiers above | restart |
| `agent` | system file only: `{socket, command, env, wipeCommand}`; `socket` (an absolute path) or `command` (an argument list) is where chat queries go; `{}` means `$XDG_RUNTIME_DIR/agentica/agent.sock` | absent: the chat echoes | live, at the next connect |

\* A reload from a socket below `privileged` (by default `swc-ctl.sock`)
takes these three keys from the system file only: the two timeouts have
Privileged IPC setters, and `terminal` is what `Super+Return` runs. The `err`
reply lists a refused overrides value as `<key> (needs privileged)`, and swc
raises an alarm. `Super+Ctrl+R` applies them.

`keyboard.repeat.*`, `pointer.accelSpeed`, `cursor.size`, `focus.borderPx`
and `focus.shade` clamp with a warning, so a reload rejects an out-of-range
value; `gamma` and `layout.masterStack.*` clamp silently. In
`ipcSockets` a value swc cannot read turns that socket off; with no socket
set to `privileged`, no socket runs `spawn`.

</details>

### The panel

`strut` is a panel with a gear button, workspaces, the focused window's
title, system readings and a clock. It is a **layer-shell** client: the
`wlr-layer-shell` protocol lets a client anchor a surface to screen edges,
outside the window layout, and reserve a strip that tiled windows leave free.

swc has no autostart list. Start `strut` inside the session: from the launcher
(`Super+R`, `strut`, `Return`), from a terminal with `strut &`, or with
`swcmsg spawn strut`. `Super+B` runs `pkill -USR1 -x strut`, which hides and
shows every running strut. One process draws one panel, on the output that
swc picks. `--edge`, `--thickness`, `--layer` and `--no-exclusive` set the
placement.

| Widget | Shows | Without a reading |
|---|---|---|
| `workspace` | ` 1 [3] 5 ` (active in brackets) and the focused title; a click switches | slot absent |
| `cpu` | `cpu: 12%`, every 1 s | `cpu --` |
| `memory` | `mem: 7.0G / 16.0G`, every 2 s | `no reading` |
| `disk` | `/ 41%` (`/`, else the largest mount), every 30 s | `disk --` |
| `temperature` | `55°C`, first CPU zone; a click lists every zone | `no reading` |
| `battery` | `87%`, `+` charging, `=` full | `no battery` |
| `network` | interface, SSID, signal, address | `no link` |
| `clock` | the time in `clock_format` | |

These are 8 of the 21 widget kinds. The other 13 print only with
`strut --probe <kind>`. In a `widgets` list that you write, they log
`widget kind <name> not available` and draw nothing. The default list holds
two of them, `radio` and `locks`, which draw nothing and log nothing. Panel
text is Latin-1; other characters draw as `?`.

The settings are the `strut` object of swc's config files: built-in defaults,
then the system file, then the overrides file, then the flags. `widgets` and
`plugins` replace as whole lists. A bad value keeps that key's default with a
warning. `pkill -USR2 -x strut` applies an edited file. `--config <path>`
reads that file instead of swc's two files; its top level is the `strut`
object itself, without the `strut` key.

| Key | Default | Values |
|---|---|---|
| `edge` | `"top"` | `top`, `bottom`, `left`, `right` |
| `thickness` | `32` | pixels |
| `layer` | `"top"` | `background`, `bottom`, `top`, `overlay` |
| `exclusive` | `true` | reserve the strip, so that tiled windows leave it free |
| `autohide` | `false` | hide to a thin strip that the pointer reveals |
| `strip_px` | `2` | thickness of that strip |
| `grace_ms` | `300` | delay before the panel hides again |
| `clock_format` | `"%H:%M"` | `%H %I %M %S %p %Y %m %d %e %a %b %%` and text |
| `sensor_poll_ms` | `1000` | period of temperature, battery and network |
| `widgets` | the default list | entries with `kind`, `enabled`, `align` (`start`, `center`, `end`), `format`, `interval_ms` |
| `plugins` | `[]` | WebAssembly plugins, see [strut](#strut) |

`format` changes the text of `cpu` (fields `usage load1 load5 load15 tasks
running`) and `memory` (`used total pct swap_used swap_total`) only;
`interval_ms` is parsed and not used. An example for `overrides.json`:

```json
{
  "strut": {
    "edge": "bottom",
    "widgets": [
      { "kind": "cpu", "format": "cpu {usage}%" },
      { "kind": "clock" }
    ]
  }
}
```

Without a `strut` object in the overrides file, strut reads the old
`~/.config/strut/config.json` in its place and logs that it is deprecated.

The gear opens a settings popup for placement, `autohide`, the clock,
`sensor_poll_ms`, Wi-Fi and airplane mode (through `nmcli`). Its `apply` row
writes the keys that differ from the system file into the `strut` object of
the overrides file, or into the `--config` file when you gave one. Plugins
and the administrator policy are in [strut](#strut).

### The agent view

The agent view is a full-screen window that `Super+A` (or
`swcmsg agent-toggle`) swaps in over the focused output and out again. The
window is `agentica-ui`, from the `agentui` module. It talks to an agent
backend, a separate project that is not part of this repository. Without the
window, `Super+A` opens swc's built-in chat overlay with the line
`Agentic workflow is not enabled`; without a backend, the window opens and
shows the same line. To try the window:

```bash
mkdir -p "$XDG_RUNTIME_DIR/agentica"
agentica-ui --pid-file "$XDG_RUNTIME_DIR/agentica/ui.pid" &
```

swc parks the window outside every workspace until `Super+A`. It takes it
only from the process whose pid is in `$XDG_RUNTIME_DIR/agentica/ui.pid` (a
regular file owned by the user and not writable by others). When
`agentui.command` is set in `/etc/swc/config.json`, swc starts that command
itself and takes the window only from that process. Another window with app
id `agentica` tiles as usual.

While the view is shown, it keeps the keyboard. Keys that act on windows do
nothing, and keys that change the workspace or start a program hide the view
first. A screen lock hides the view. The window's keys and settings and the
two NixOS modules are in [agentui](#agentui).

### Environment variables

Read by `compositor`:

| Variable | Default | Effect |
|---|---|---|
| `COMPOSITOR_TERM` | `foot` | terminal for `Super+Return`, autostart and the help; one program, no arguments; the key `terminal` wins |
| `COMPOSITOR_LOCK_CMD` | `swaylock -f -c 000000` | command for `Super+L`, run with `sh -c`; blank means the default |
| `COMPOSITOR_IDLE_SECONDS` | off | seconds without input before swc ends the session (it does not lock); `0` = off; the key `idle.timeoutSeconds` wins |
| `COMPOSITOR_SCREEN_OFF_SECONDS` | `420` | seconds without input before the outputs turn off; `0` = never; the key `idle.screenOffTimeoutSec` wins |
| `COMPOSITOR_AUTOSTART` | unset | any value, also empty, opens a terminal at start-up |
| `SWC_CONFIG` | `/etc/swc/config.json` | path of the system config file |
| `SWC_OVERRIDES` | `$XDG_CONFIG_HOME/swc/overrides.json`, else `$HOME/.config/swc/overrides.json` | path of the overrides file |
| `SWC_HEADLESS_OUTPUTS` | unset | a number N above 0: headless backend with N outputs of 1920x1080, no session, no input devices |
| `SWC_VIRTUAL_INPUT` | unset | `1`: create the virtual keyboard and pointer globals, so any client can inject input; for tests |
| `WLR_LOG` | `error` | log level `silent`, `error`, `info` or `debug`; swc reads it and sets the wlroots level |
| `XDG_RUNTIME_DIR` | none | directory of the sockets and of the agent view's pid file; unset means no IPC |
| `XCURSOR_THEME`, `XCURSOR_SIZE` | `default`, `24` | cursor theme and size when the config sets none |
| `XCURSOR_PATH` | `$XDG_DATA_HOME/icons`, `~/.icons`, `/usr/share/icons` and more | where cursor themes are searched |
| `HOME` | inherited | `Super+P` saves to `$HOME/Pictures/Screenshots/` |
| `PATH` | inherited | programs the launcher offers and swc starts |

Read by the other programs:

| Variable | Read by | Effect |
|---|---|---|
| `WAYLAND_DISPLAY` | `strut`, `agentica-ui` | the compositor's socket; swc sets it for every program it starts |
| `XDG_RUNTIME_DIR` | `strut`, `agentica-ui`, `swcmsg` | the sockets; without it `strut` shows no workspaces |
| `SWC_OVERRIDES`, `XDG_CONFIG_HOME`, `HOME` | `strut`, `agentica-ui`, `swcmsg check-config`, `swcmsg watch-config` | the overrides file, as above |
| `SWC_CONFIG` | `strut` | the system file, as above; `check-config` ignores it |
| `XCURSOR_THEME`, `XCURSOR_SIZE` | `strut`, `agentica-ui` | the pointer cursor over their surfaces; swc sets them |
| `SWC_AGENTUI_CONFIG` | `agentica-ui` | settings file, default `/etc/swc/agentui.json` |
| `STRUT_POLICY` | `strut` | administrator policy file, default `/etc/strut/policy.json` |

swc sets `WAYLAND_DISPLAY`, `XCURSOR_THEME` and `XCURSOR_SIZE` for the
programs it starts. wlroots itself reads `WLR_RENDERER`, `WLR_BACKENDS` and
the other `WLR_*` variables; the VM and the checks set `WLR_RENDERER=pixman`.

## Modules in depth

swc is six Mill modules in one `build.mill` (Mill is the Scala build tool).
Scala Native compiles Scala to a native executable. `core` builds for the JVM,
where the tests run, and for Scala Native; the other five are native only.

```text
core            pure Scala: core.jvm (tests), core.native
 ├── compositor   bin/compositor     the wlroots shell
 ├── swcmsg       bin/swcmsg         the IPC client
 └── strutlib     static library     the Wayland-client library
      ├── strut     bin/strut          the panel
      └── agentui   bin/agentica-ui    the agent view window
```

### core

`core/` is the window manager without the display server, plus the pure
halves of IPC, configuration, the panel and the agent window. It has no
wlroots, Wayland or C binding, so all of it is tested on the JVM. It depends
on `kyo-prelude` and `jsoniter-scala` and compiles `ipc/src` of swc-ipc,
`font/src` of pixfont and `zipper/src` of zipper with its own sources
([Repositories at build time](#repositories-at-build-time)).
`core.native` adds two native-only roots: pixfont's `font/src-native` and
`core/src-native/core/widget/RasterNative.scala`, which draws into a pointer.

#### core package map

| Package (`core/src/core/`) | Holds | Main types |
|---|---|---|
| `state` | state, config, effect enum, every event handler | `CompositorState`, `CompositorConfig`, `ShellEffect`, `EventHandler`, `KeyActionHandler` |
| `windows` | window and focus model, title-bar and focus-cue policy | `WindowState`, `WindowList`, `FocusModel`, `Decoration`, `FocusCue` |
| `layout` | pure layout functions | `LayoutKind`, `WorkspaceLayout`, `MasterStackLayout`, `MaximizeLayout` |
| `input` | input events, chords, actions, binding table, help text | `InputEvent`, `KeyBindingMap`, `Action`, `HelpText`, `Modifiers` |
| `geometry` | integer geometry | `Rect`, `Point`, `Vec2`, `DamageRegion` |
| `output` | outputs, workspaces, output config, config reload | `OutputInfo`, `Workspace`, `WorkspaceId`, `OutputOrder`, `ConfigReload` |
| `config` | overrides overlay, key table, live settings, window rules | `ConfigOverrides`, `ConfigKeys`, `LiveSettings`, `WindowRulesConfig` |
| `ipc` | IPC admission, dispatch, limits, status cache, agent pipe protocol | `IpcGate`, `IpcDispatch`, `StatusCache`, `AgentCodec`, `AgentRequest`, `ChatEvent` (file `AgentProtocol.scala`) |
| `launcher` | launcher completion over `$PATH` | `PathSearch`, `PathWalk`, `LauncherView` |
| `log` | wlroots log level from `WLR_LOG` | `LogLevel` |
| `panel` | the `strut` panel model and built-in widgets | `Panel`, `PanelVisibility`, `PanelView`, `WidgetConfig` |
| `sys` | `/proc` and `/sys` parsers and text, one sub-package per widget family | `CpuStat`, `MemInfo`, `PowerSupply` |
| `plugin` | policy of the panel's WASM plugins | `PluginConfig`, `TierPolicy`, `PluginLife` |
| `widget` | draw commands, rasteriser, text area, widget input | `Draw`, `Raster`, `CellFont`, `TextArea` |
| `chat` | chat overlay and agent window state and layout | `ChatState`, `ChatWindow`, `Transcript` |
| `agent` | agent transport seam, line reader | `AgentLink`, `LineReader` |
| `text` | control-character filter for untrusted text | `Sanitize` |
| `resource` | release of native handles in reverse order | `ResourceScope` |

#### core state and effects

The state is one immutable value, `core.state.CompositorState`: outputs (each
with nine `Workspace`s holding the windows), focus, grab, launcher, chat, idle
and lock flags, `urgentOrder` and `scratch` (the agent view slot). The shell
keeps it and the read-only `CompositorConfig` in `Server.wm` and
`Server.config`; `core` holds no C pointer.

Handlers use Kyo, a Scala effect library. An effect library lets a function
describe what it needs, such as a config or a state, and the caller supplies
it later. A Kyo value of type `A < S` is a computation that produces an `A`
and needs the effects `S`; the list `S` is the *effect row*. From the code:

```scala
// core/src/core/state/EventHandler.scala
type Effects = Env[CompositorConfig] & Var[CompositorState] & Emit[ShellEffect]

def run[A](config: CompositorConfig, state: CompositorState)(
  pipeline: A < Effects
)(using Frame): (CompositorState, Chunk[ShellEffect], A) = ...

// core/src/core/state/KeyActionHandler.scala
def handleKey(event: KeyEvent)(using Frame): Boolean < EventHandler.Effects = ...

// core/src/core/state/WindowActions.scala
def toggleFloating(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) = ...
```

| Effect | What it gives a handler | Calls |
|---|---|---|
| `Env[CompositorConfig]` | read access to the configuration | `Env.get` |
| `Var[CompositorState]` | read and replace the state | `Var.get`, `Var.set`, `Var.update` |
| `Emit[ShellEffect]` | append a decision for the shell | `Emit.value` |

A handler that needs less declares less, as `toggleFloating` shows.
`EventHandler.run` handles the three effects and evaluates the computation
synchronously with `.eval`, on the calling thread. It applies
`UrgencyHandler.clearFocused` and returns the new state, the effects and the
result. No asynchronous, fiber or IO effect is used. `Abort` serves only
`EventHandler.runAbort`, used by tests. In `core`, only `core.state`,
`LiveSettings` and `IpcDispatch` import Kyo; the compositor, to call `run`.

`ShellEffect` is an enum of 50 cases. The shell carries them out in
`executeEffect` in `compositor/src/main/scala/compositor/Effects.scala`, after
it drops what `SessionLockHandler.allowedWhileLocked` or
`ScratchHandler.allowedWhileShown` refuse.

| Group | Example cases |
|---|---|
| geometry and visibility | `RetileOutput`, `ShowWindow`, `SetFullscreen`, `SetStackLayer`, `MoveWindow` |
| seat, focus and pointer | `SetKeyboardFocus`, `ForwardKeyToClient`, `PointerEnter`, `WarpCursor` |
| processes and session | `SpawnProcess`, `CloseWindow`, `TerminateDisplay`, `ChangeVt` |
| display and power | `AdjustBrightness`, `SetGamma`, `SetScreenOff`, `ReloadConfig` |
| session lock | `SessionLocked`, `SessionUnlocked`, `LockCue` |
| overlays and agent view | `ShowLauncher`, `ShowChat`, `AgentQuery`, `ShowScratch` |
| log | `Warning` |

[The path of one event](#the-path-of-one-event) traces `Super+J`.

#### core windows, workspaces and outputs

- A `WindowId` is an opaque `Long` from `nextId`. A `WindowState` has
  `title`, `appId`, `geometry` and the flags `floating`, `fullscreen`,
  `minimized`, `maximized` (`Both`, `Vertical`, `Horizontal`), `ontop` and
  `urgent`. Fullscreen and floating exclude each other.
- A `WindowList` is newest first. The first shown window is the master.
- Each workspace has a `FocusModel` with a history of 32 (click-to-focus).
- An activation request marks a window urgent instead of focusing it.
- Each output has workspaces 1–9. A removed output's windows move to the
  active workspace of the first output left in `outputOrder`.
- `FocusOutput(i)` and `MoveToOutput(i)` index `outputOrder`, which is
  hot-plug order. Next and previous use `OutputOrder.spatial`.

#### core layouts

Each workspace has one `LayoutKind`; the cycle follows the table order.

| Case | IPC name | What it does |
|---|---|---|
| `Tile` | `tile` | master column `masterRatio` wide (0.55) with `masterCount` windows (1), beside a stack |
| `TileLeft` | `tileleft` | `tile` mirrored |
| `TileBottom` | `tilebottom` | `tile` transposed |
| `TileTop` | `tiletop` | `tile` transposed and mirrored |
| `Fair` | `fairv` | an equal grid of `ceil(sqrt n)` rows (two windows: one row of two), filled column by column |
| `FairHorizontal` | `fairh` | the equal grid in the other orientation |
| `Max` | `max` | every window gets the whole area; the focused one is raised |
| `Floating` | `floating` | arranges nothing; a window whose corner is outside the usable area moves to its corner (`WorkspaceLayout.floatingPosition`) |

`isTile` is true for the first four. The master chords act only there; the
ratio steps by 0.05 within 0.1–0.9. The shell calls one pure function:

```scala
WorkspaceLayout.arrange(kind: LayoutKind, config: MasterStackConfig,
  windows: WindowList, available: Rect): Map[WindowId, Rect]
```

It places only tiled windows (shown, not floating, fullscreen or maximized)
inside the output's usable area. `MaximizeLayout` places maximized windows.

`MasterStackSpec` checks with ScalaCheck: no overlap, inside the area, full
coverage, determinism. `TileVariantsSpec` and `FairLayoutSpec` check coverage
and overlap of the other kinds. `WorkspaceLayoutSpec` pins order and names.

#### core window rules

A rule is `WindowRule(appIdPattern, output, workspace, floating, follow,
decorations)`. `appIdPattern` is an unanchored regex search over the app id.

- At map, `WindowHandler.placeWindow` applies the first matching rule's
  `output`, `workspace`, `floating`, `follow`; a later app id change does not.
- `decorations` is decided at the first commit, under `decorations: on`, by
  `Decoration.modeFor` (first rule that matches and sets it). The first app
  id change after that re-decides it once (`Decorations.onAppIdChanged`).
- A window the agent-view slot claims (`ScratchHandler.claim`) gets no rule.

#### core key matching and help

1. `KeyBindingMap.dispatch` ignores releases and strips Caps Lock and Num Lock.
2. The `Modifiers` mask and the keysym must equal the binding's exactly.
3. `KeyboardHandler` tries the translated keysym, then the level-0 keysym of
   the active layout. So `Super+Shift+1` matches the binding declared on `1`,
   although xkb translates the key to `!` on a US layout.
4. VT switches are checked first and never reach the client.
5. While the launcher or chat is open, the overlay takes every press.
6. Otherwise a press that matches nothing goes to the client as
   `ForwardKeyToClient`. Every release is forwarded.

`KeyBindingMap.default` holds 94 bindings. Each is added with
`Builder.bind(group, text)(chords*)(action)` or
`Builder.bindRange(group, text)(range)(chord)(action)` with its `HelpEntry`;
`HelpText` renders them for `Super+S`, so the help cannot drift. While locked,
`SessionLockHandler.keyAction` passes only media keys and VT switches.
`ScratchHandler.chordWhileShown` gates chords while the agent view is shown.

#### core idle and lock policy, and tests

- `IdleHandler.checkScreenOff` powers outputs off after `screenOffTimeoutMs`
  (420000), until the next input.
- `IdleHandler.checkIdle` ends the session after `idleTimeoutMs` (0, off).
- `SessionLockHandler` models ext-session-lock-v1. A lock whose client died
  stays locked until a new client unlocks.
- The key bindings are compiled in. No configuration key changes them.

Suites in `core/test/src/core/<package>/` mirror the packages and use munit
and munit-scalacheck. Handler specs build on
`core/test/src/core/state/StateHarness.scala` (one 1920x1080 output) and
assert on the `(state, effects, result)` triple. One suite:
`mill core.jvm.test.testOnly core.layout.MasterStackSpec`.

### compositor

`compositor/` is the compositor proper: it owns display and input and draws
the clients' windows. It alone links wlroots (a C library of compositor parts,
called through FFI: calls from Scala into C), plus `wayland-server`,
`xkbcommon`, `pixman-1` and `libinput`. It turns signals into `core` events
and carries out the returned `ShellEffect`s.

#### compositor lifecycle

`Main.main` starts swc in this order:

1. Reads `COMPOSITOR_TERM`, `COMPOSITOR_LOCK_CMD`, `COMPOSITOR_IDLE_SECONDS`
   and `COMPOSITOR_SCREEN_OFF_SECONDS`.
2. Reads `WLR_LOG` and calls `helper_log_init` before any other wlroots call.
3. `ConfigFile.readConfig` reads both config files; file values win.
4. `wl_display_create`.
5. `initBackend`: the headless backend when `SWC_HEADLESS_OUTPUTS` is above 0,
   else `wlr_backend_autocreate` with the seat session. Then the renderer
   (which registers the buffer protocols) and the allocator.
6. `initProtocols` creates the protocol globals.
7. `initScene` creates the scene trees and the session-lock manager.
8. `initCursor` creates the cursor and exports `XCURSOR_THEME`, `XCURSOR_SIZE`.
9. `registerGlobalListeners` wires backend, shell, cursor and seat signals.
10. `startBackend` opens the socket, starts the backend, sets `WAYLAND_DISPLAY`.
11. The terminal (if `COMPOSITOR_AUTOSTART`), `IpcServer.init`, `Scratch.start`,
    idle and screen-off timers, the optional screen cycle, `initSignalHandlers`.
12. `wl_display_run`; when it returns, `shutdown()`.

Shutdown and signals:

- `shutdown()` closes IPC, stops the agent and agent view, closes every
  window and layer surface, removes the listeners, then destroys allocator,
  renderer, backend, session (giving the VT back) and display.
- `fatal()` only logs, destroys the session (releasing the VT) and exits 1.
- SIGTERM, SIGINT and SIGHUP write a byte to a self-pipe; the event loop calls
  `wl_display_terminate`. (The runtime has several threads, so a signal mask
  cannot route the signal.) SIGPIPE is ignored; spawned programs reset it.

#### compositor C bridge

wlroots keeps state and signals in C struct fields, such as
`backend->events.new_output`, and has macros. Scala treats every wlroots type
as an opaque `CStruct0` and reads structs only through C. A function with only
pointers and scalars gets a direct extern; a struct field, a macro, an inline
function or a struct by value gets a C helper. The three layers:

1. **C helpers** in `compositor/resources/scala-native/wlr_helpers.c`: getters
   (`helper_output_get_scale`), macro wrappers (`helper_signal_add`), struct
   builders (`helper_xdg_popup_unconstrain`), out-arrays
   (`helper_output_current_mode`).
2. **`ffi/Helpers.scala`**: `@extern` declarations of the helpers, plus
   wlroots functions bound under `helper_*` names with `@name`.
3. **Direct externs** with library names in `ffi/Wlroots.scala`
   (`wlr_session_change_vt`) and `ffi/Wayland.scala`.

#### compositor listeners and id maps

`Listeners.listen(signal, callback, ctx)` in `Server.scala` allocates a
`wl_listener` in C whose `notify` is a Scala function pointer. That pointer
cannot capture, so per-object state goes in `ctx`, kept in a map keyed by the
listener; the callback (a `CFuncPtr2` `val`) calls `Listeners.getContext`.
Each object calls `Listeners.remove` in its destroy handler: wlroots asserts
that a destroyed object has no listener.

| Map in `Server` | From | To |
|---|---|---|
| `ptrMap` | `WindowId` | `wlr_xdg_toplevel` |
| `sceneTreeMap` | `WindowId` | the window's scene tree |
| `outputPtrMap` | `OutputId` (the connector name) | `wlr_output` |

Backwards, a window's scene tree holds its toplevel in `node.data`.
`helper_scene_node_get_toplevel_data` returns the first non-null `node.data`
above a hit. The focus-border tree uses `node.data` as its input-transparent
marker; set it on no other tree inside a window.

#### compositor scene graph

The *scene graph* (`wlr_scene`) is a tree that wlroots renders and
damage-tracks. Bottom to top:

1. background: one rectangle over the output layout;
2. layers `background` and `bottom`: layer-shell surfaces;
3. applications: the `Normal`, `OnTop` and `Fullscreen` stack layers;
4. layer `top`: layer-shell surfaces;
5. scratch: the agent view window;
6. launcher, chat and reload banner: swc's own widgets;
7. layer `overlay`: layer-shell surfaces;
8. lock: lock covers and lock surfaces.

`Tiling.retileOutput` applies `WorkspaceLayout.arrange` and reports each
rectangle back (`Effects.syncGeometry`). swc's widgets and title bars are CPU
buffers (`launcher_render.c`) drawn by `core.widget.RasterNative`.

#### compositor outputs

- **Bring-up**: a DRM connector (*DRM/KMS* is the kernel display interface)
  is off for one second, then one commit sets mode, transform and scale.
- **Mode**: `ModeSelect.choose` takes the configured mode, else the preferred.
- **Position**: `position`, a `mirror` (no workspaces), or automatic.
- **Hot-plug**: the same path; the wait is a timer once the loop runs.
- **DPMS**: screen-off disables outputs; power-on re-applies their settings.
- **Gamma**: a linear ramp in the gamma table; headless outputs have none.
- **Reload**: re-applies what differs; a changed `mirror` needs a restart.

#### compositor input

Only keyboards and pointers are handled; other devices are logged. The
*seat* groups one user's input devices; swc has one, `seat0`.

- Keymap and repeat come from `config.keyboard`. A keymap libxkbcommon
  rejects gives a new keyboard the `us` default, and leaves a running keyboard
  on its previous keymap at reload. A virtual keyboard keeps its client's.
- An unplugged keyboard goes to `core` as `KeyboardRemoved`.
- Pointer settings go to libinput per device. Natural scroll is always set
  (mouse off, touchpad on by default). An unset optional field keeps
  libinput's default; one the device lacks is skipped.
- Motion runs `PointerMoved` (pointer focus), buttons `ForwardPointerButton`;
  scroll and touchpad gestures go to the client directly.
- A pointer lock freezes the cursor; relative motion still reaches the
  client. A confine request is acknowledged as active but not enforced.
- Clipboard, primary selection and drag and drop work.

#### compositor shells and surfaces

An *xdg toplevel* is an application window (xdg-shell protocol). *Layer
shell* is the protocol for panels; a layer surface can claim an *exclusive
zone*, a strip that windows do not cover.

- **Toplevels** (`Toplevels.scala`): configured on first commit, mapped on the
  output under the cursor.
- **Popups** (`Popups.scala`): kept inside the usable area of the output
  that holds their root toplevel (`PopupPlacement`).
- **Layer surfaces** (`LayerShell.scala`): exclusive zones first, the rest is
  the *usable area*.
- **Session lock** (`SessionLock.scala`): one lock, a cover per output, pointer
  input to lock surfaces only.
- **Security context**: a sandboxed client does not see the globals in
  `swc_sandbox_hidden`.

#### compositor IPC, processes, logs and config reload

- IPC sockets are `wl_event_loop` fd sources ([request path](#ipc-request-path)).
- `Processes.spawnProcess` double-forks, so a program is never swc's child:
  swc reaps the middle process on a 10 ms timer, init (or the nearest
  subreaper) reaps the program. `agentui.command` and the agent process are
  single forks, so swc knows their pid.
- Logs go to stderr. Text typed on the keyboard reaches no log at any
  `WLR_LOG` level (`checks/typed-text-canary-test.sh`, run at `debug`). An
  IPC line that does not parse is logged (its first 80 bytes) in the
  `ipc-parse-error` alarm.

Start-up config is lenient (a bad key is logged and skipped). `reload-config`
(`ConfigFile.reloadConfig`, `core.output.ConfigReload`) has two stages:

1. Validation is all or nothing: a section-reader warning, an untrusted
   overrides file or a system-only key in it rejects both files, and the
   running configuration stays.
2. A file that validates is applied. The reply is then `err` with
   `<files>: applied; not applied: …` when an item could not take effect: a
   keymap or cursor theme the hardware side rejects, a change that needs a
   restart (`ipcSockets`, `agentui.command`, `mirror`), gamma an output cannot
   take, or a key refused to a caller below `privileged`.

#### compositor threading, memory, limits and tests

- swc's code runs on one thread: every callback runs in `wl_display_run`, and
  long work runs in timer steps (`PathScan.scala`). No GC option is set; C
  memory is freed explicitly.
- No XWayland. No touch, tablet or switch devices.
- Build inside `nix develop`: `build.mill` runs `pkg-config` and `which clang`.
- No unit tests; [checks and vm](#checks-and-vm) cover the shell.

<details>
<summary>Compositor source map</summary>

| File (`compositor/src/main/scala/compositor/`) | Responsibility |
|---|---|
| `Main.scala` | start-up, signal pipe, shutdown, VT switch, cursor theme |
| `Server.scala` | handles, `wm`, `config`, id-to-pointer maps, `Listeners`, `commitState` |
| `Effects.scala` | `executeEffect`, `syncGeometry` |
| `Toplevels.scala` | xdg toplevels, client requests, `focusWindow` |
| `Popups.scala` | xdg popups |
| `LayerShell.scala` | layer surfaces, exclusive zones, usable area |
| `Tiling.scala` | `retileOutput`, stack layers, maximize |
| `Outputs.scala` | bring-up, modes, mirror, hot-plug, frame commit, DPMS, gamma |
| `InputDevices.scala` | keyboards and pointers, keymap, libinput settings, key events |
| `Pointer.scala` | motion, buttons, hit test, clipboard, constraints, gestures |
| `SessionLock.scala` | session lock |
| `IdleTimers.scala` | idle, screen-off and screen-cycle timers |
| `Decorations.scala` | xdg-decoration and server-side title bars |
| `FocusCues.scala` | focus border and title-bar shade |
| `Launcher.scala` | launcher, chat overlay, reload banner |
| `PathScan.scala` | `$PATH` scan for the launcher |
| `ConfigFile.scala` | `readConfig`, `reloadConfig` |
| `IpcServer.scala` | IPC sockets, client lines, subscribers, alarms |
| `Processes.scala` | spawning and reaping |
| `Scratch.scala` | agent view slot, spawns `agentui.command` |
| `AgentSupervisor.scala` | the configured agent process or agent socket |
| `Backlight.scala` | screen and keyboard backlight through `/sys/class` |
| `Log.scala` | `logLine`, `fatal` |
| `ffi/Wlroots.scala` | direct externs to wlroots |
| `ffi/Wayland.scala` | direct externs to `wl_display_*` |
| `ffi/Helpers.scala` | externs of the C helpers and `@name` bindings |
| `ffi/IpcFfi.scala` | event-loop fd, timer and idle sources, signal pipe, clock |
| `ffi/AgentFfi.scala` | glibc `execvpe` |
| `compositor/resources/scala-native/wlr_helpers.c` | the C helpers |
| `compositor/resources/scala-native/launcher_render.c` | a `wlr_buffer` over CPU ARGB8888 memory |
| `compositor/resources/scala-native/protocols/` | server headers generated by `wayland-scanner` |

</details>

### swcmsg and the IPC protocol

The protocol is the library `swc-ipc`: data types and pure functions, no
sockets. `core` compiles it, so the compositor, `swcmsg` and `strut` share the
types. `swcmsg/` is the client; its commands are in [swcmsg](#swcmsg).

#### IPC request path

1. `IpcServer` accepts a connection and checks the peer's uid (`SO_PEERCRED`).
2. `IpcGate.admit` parses and checks the tier (`Capability.authorize`); a
   failure is an `err` or `denied` reply.
3. `EventHandler.run` interprets `IpcDispatch.dispatch(cmd)`: reply, new state
   and effects.
4. `Server.commitState` stores the state at once; `IpcServer.statusChanged`
   pushes a changed `status` frame to subscribers, before the reply.
5. The server writes the reply, closes (`subscribe` stays open) and runs the
   effects; one that changes the state commits and pushes again.
   `reload-config`, `gamma-set` and `gamma-reset` run their effect first, so
   their reply is the outcome.

#### IPC wire format

Newline-delimited JSON on a Unix stream socket: one command line, one reply
line, close (`subscribe` stays open). A command has a kebab-case `"cmd"`:

| Field | Commands |
|---|---|
| `args` (array of strings) | `spawn` |
| `value` | `layout-set-master-ratio`, `layout-set-master-count`, `gamma-set` |
| `index` | `focus-output`, `move-to-output` |
| `workspace` | `switch-workspace`, `move-to-workspace` |
| `seconds` | `set-idle-timeout`, `set-screen-off-timeout`, `screen-cycle` (optional) |
| `text` | `chat` |

A reply has a `"type"` field and ends with `"tier"`, the grant of the socket
that served it. An absent optional field is left out, never `null`.

```json
{"cmd":"switch-workspace","workspace":3}
{"type":"ok","tier":"control"}
{"type":"status","outputs":[{"name":"eDP-1","focused":true,"activeWorkspace":2,"occupiedWorkspaces":[1,2],"focusedWindowTitle":"foot","layout":"tile"}],"agent":"absent","tier":"observe"}
{"type":"err","message":"line too long (max 4095 bytes)","tier":"control"}
{"type":"denied","command":"spawn","required":"privileged","tier":"observe"}
{"type":"alarm","kind":"ipc-denied","socket":"swc-ro.sock","granted":"observe","pid":4242,"command":"spawn","required":"privileged","tier":"observe"}
```

| `type` | Fields |
|---|---|
| `ok` | none |
| `err` | `message` |
| `denied` | `command`, `required` |
| `windows-listed` | `windows`: `[{id, title, appId, mapped, urgent, geometry?}]` |
| `focused-window` | `id?` |
| `outputs-listed` | `outputs`: `[{name, width, height, layoutX, layoutY, activeWorkspace, focused, layout, usableArea}]` |
| `focused-output` | `name?` |
| `status` | `outputs`: `[{name, focused, activeWorkspace, occupiedWorkspaces, focusedWindowTitle?, layout}]`, `agent` (`shown`, `hidden`, `absent`) |
| `alarm` | `kind` (`ipc-denied`, `ipc-parse-error`, `ipc-line-too-long`, `ipc-peer-uid`), `socket`, `granted`, `pid`, `command?`, `required?`, `detail?` |

swc logs each alarm as one `[ipc] ALARM kind=…` line and pushes it to every
subscriber on every socket. The client that caused an `ipc-denied`,
`ipc-parse-error` or `ipc-line-too-long` alarm gets a `denied` or `err`
reply; an `ipc-peer-uid` client is closed with none.

#### IPC tiers, sockets and grants

| Socket in `$XDG_RUNTIME_DIR` | Default tier | Runs |
|---|---|---|
| `swc.sock` | Privileged | every command |
| `swc-ctl.sock` | Control | Observe and Control commands |
| `swc-ro.sock` | Observe | Observe commands |

Observe reads state. Control changes the session but runs no program.
Privileged runs a program or weakens the session: `spawn`, `exit`,
`set-idle-timeout`, `set-screen-off-timeout`, `chat`. `Capability.of` has no
default case, so a command without a tier does not compile.

`ipcSockets` in the system file sets the grants at start-up, for example
`{"ipcSockets": {"swc.sock": "control"}}`. Values are `privileged`,
`control`, `observe` or `off`.

- A value that is not a string, or not one of the four, turns that socket off.
- An `ipcSockets` that is not an object, or a system file that cannot be read
  or is not a JSON object, turns `swc.sock` off and keeps the other two.
- The overrides file cannot set it; a change needs a restart, not a reload.

The tiers do not separate processes of one user: any process with swc's uid
can open any socket.

#### IPC limits

| Limit | Value |
|---|---|
| Socket file | mode `0600`, close-on-exec, backlog 16 |
| Peer | same uid as swc, else closed with an alarm |
| Command line | 4095 bytes, else `err` and close |
| First complete line | within 5 s, else close |
| Connections per socket file | 64, subscribers included |
| Slow subscriber | frames dropped while full, then the current status once |
| `swcmsg` deadline | 10 s for connect, write and reply; `subscribe` waits for frames without a deadline |
| `swcmsg spawn` arguments | not escaped: each is put between `"` as raw JSON; an argument with `"` or `\` can get an `err` reply, be decoded (`\t` becomes a tab) or be split in two |

#### IPC scripting and subscribing

Any program that writes one line works:

```bash
s=$XDG_RUNTIME_DIR/swc-ro.sock
printf '{"cmd":"get-status"}\n' | socat - UNIX-CONNECT:$s
```

A subscriber sends `{"cmd":"subscribe"}` and keeps both directions open: swc
ends the subscription when the client closes its write side. The first frame
is the current status. Later frames follow changes (`StatusCache`).

A Scala 3 client uses `IpcCodec.encodeCommand` and `IpcCodec.parseEnvelope`;
`swc-ipc` has no released Maven artifact, so add its `ipc/src` as a source
root, as `core` does, or publish it locally. The protocol is pre-1.0.

### strutlib

`strutlib/` is the static library under swc's Wayland *clients* (programs that
ask a compositor to show surfaces). It links `wayland-client`,
`wayland-cursor` and `xkbcommon`; `strut` and `agentui` compile its C in.

| File | Role |
|---|---|
| `strutlib/resources/scala-native/strut_helpers.c` | the C shim: registry, surfaces, `wl_shm` buffers, seat, keymap, repeat, timers, signal pipe |
| `strutlib/resources/scala-native/protocols/` | client stubs for layer shell v4 and xdg-shell; the `README.md` there regenerates them |
| `strutlib/src/strutlib/Loop.scala` | `runLoop`: one `poll(2)` over display, tick timer, signal pipe, auto-hide grace timer and status fd |
| `strutlib/src/strutlib/Surface.scala` | `Surface.Layer(edge, thickness, layer, keyboardInteractivity)` and `Surface.Toplevel(appId, title, minSize)`: `create`; for a toplevel, `sync` (ack, buffer pair) and `present` |
| `strutlib/src/strutlib/Input.scala` | pointer and key queues, `KeyEvent` |
| `strutlib/src/strutlib/Paint.scala` | rasters a `core.widget.Draw` list into a buffer |
| `strutlib/src/strutlib/Config.scala` | layered config load, atomic save |
| `strutlib/src/strutlib/SwcControl.scala` | one-shot `switch-workspace` to swc |

The shim owns every listener. Text uses pixfont's Spleen fonts, Latin-1 only:
characters above U+00FF draw as `?` (one per UTF-16 unit), and U+007F to
U+009F draw blank.

### strut

`strut/` is the panel, a layer-shell client that links strutlib and
`wasmtime` ([The panel](#the-panel) covers its use).

#### strut internals and limits

| Where | What |
|---|---|
| `strut/src/strut/Main.scala` | the shell: flags, popups, loop callbacks |
| `strut/src/strut/sys/` | one I/O-only `*Reader.scala` per widget family |
| `strut/src/strut/SwcStatusSource.scala` | `subscribe` on `swc-ro.sock` |
| `strut/src/strut/plugin/` | the wasmtime plugin host |
| `strut/resources/scala-native/strut_wasm.c` | C glue for the wasmtime C API |

Decisions are pure in `core`: `core.panel.Panel` (anchor, size, zone),
`PanelVisibility` (`Hidden`, `Revealed`, `Pinned`; only `Pinned` reserves the
zone), `PanelView` (draws, click targets), `core.sys.<family>` (parsers).
Limits:

- 8 of the 21 widget kinds draw in the bar; the others print only through
  `strut --probe <kind>`.
- `radio` and `locks` are in the default list and draw nothing. A `widgets`
  list that names them, or any kind outside the eight, logs
  `widget kind <name> not available`.
- `interval_ms` is not used. `format` changes `cpu` and `memory` only.

#### strut WASM plugins

A plugin is a WebAssembly *component* (a module whose typed interface is in
WIT, the WebAssembly interface language) that draws one slot. strut hosts it
with the wasmtime C API and a 10 ms epoch ticker. The contract is
`strut/wit/strut-widget.wit` (`strut:widget@0.2.0`; `0.1.0` is also accepted,
`strut/wit/frozen/`). Draws name a theme slot, never a colour.

<details>
<summary>WIT excerpt: strut:widget@0.2.0</summary>

```text
interface widget {
  init: func(max: size) -> result<_, string>;
  poll-interval-ms: func() -> u32;
  handle: func(ev: input) -> bool;   // input: tick(u64), enter, leave, motion, button
  render: func() -> frame;           // frame: size + list of rect/text draws
}
interface host { log: func(msg: string); }
interface procfs {
  enum file { stat, meminfo, loadavg, uptime, swaps, diskstats, mountinfo }
  read: func(f: file) -> result<string, string>;
}
interface types { enum slot { fg, dim, accent, warn, error, bg } /* … */ }
world widget-pure     { import host; export widget; }
world widget-readonly { include widget-pure; import procfs; /* + WASI fs, clocks, io */ }
world widget-net      { include widget-readonly; /* + WASI sockets, http */ }
```

</details>

**Tiers.** The user sets `"tier"` in a `plugins[]` entry or uses
`--plugin <path>:<tier>`. strut compares the imports with the tier before any
guest code runs. An import outside the tier makes the plugin dead.

| Tier (world) | Imports |
|---|---|
| `pure` (`widget-pure`), default | `host.log` |
| `readonly` (`widget-readonly`) | + `procfs`, WASI clocks, streams, read-only preopens |
| `net` (`widget-net`) | + WASI TCP, name lookup, outgoing HTTP; a policy with `plugins.network: false` skips the plugin |

| `plugins[]` key | Default | Meaning |
|---|---|---|
| `name` | required | `[a-z0-9-]{1,32}` |
| `path` | required | the `.wasm` file; `~` expands |
| `tier` | `"pure"` | `pure`, `readonly` or `net` |
| `preopen` | see below | `"/path"` or `{"host": …, "guest": …}` |
| `budget_ms` | `50` | deadline per call, 1–1000 |
| `recycle_after` | `3600` | rebuild after this many renders; 0 = never |
| `align` | `"end"` | `start`, `center` or `end` |

A `--plugin` flag names the plugin after the file without `.wasm`, gives it
no preopens and the defaults above, and replaces a `plugins[]` entry of the
same name.

**Preopens.** Readonly and net guests get only their read-only preopens, and
no arguments or environment; output goes to strut's stderr. Without a
`preopen` key, a `plugins[]` entry gets `/sys`, `/proc/pressure`,
`/proc/asound` and `/proc/sys/kernel`. A path that does not resolve kills the
plugin, so write `"preopen": []` when none is needed. After `realpath`,
strut refuses:

- `/`, and `/dev`, `/etc`, `/run` with everything under them;
- `$XDG_RUNTIME_DIR` and `$HOME`, their ancestors and everything under them;
- `/proc` itself, and `/proc/<pid>`, `/proc/self`, `/proc/thread-self` with
  everything under them.

A relative host or guest path drops the `plugins[]` entry with a warning.

**Policy.** The cap `/etc/strut/policy.json` (`$STRUT_POLICY`), read once at
start, limits `plugins.enabled`, `.preopen`, `.procfs`, `.network` and
`widgets`. No file means no cap. A file that omits a key, or that cannot be
read or parsed, gets that key's safe default (for `plugins.preopen`, the four
default roots). A grant outside `plugins.preopen` is dropped with a warning.

**Deadline and life cycle.** Each guest call has an epoch deadline of
`max(1, budget_ms / 10)` ticks of 10 ms. There is no fuel or memory limit.
strut keeps the first 256 draws of a frame, cuts each text at 1024 bytes and
clamps the frame size to `max`, each with a warning (shown with
`--log-plugins`). `procfs.read` returns at most 64 KiB.

1. `init(max)`, `poll-interval-ms`, one `render`. In the bar, `max` is 192 ×
   the thickness (thickness × 192 on a side edge). An interval of 0 means
   never; strut raises a smaller one to 100, caps it at 3,600,000, and warns.
2. Every interval, `handle(tick(ms))`, and `render` when it returns `true`.
3. A trap, missed deadline, `init` error or non-frame `render` result shows
   `!<name>`. strut rebuilds and retries every 5 s, at most three times in one
   60 s episode; when the third retry also fails, the plugin is dead.
4. Every `recycle_after` renders, the instance is rebuilt.

**Build and check offline.** In `nix develop`, with `strut` on `PATH` (for
example `nix build .#strut` and `PATH=$PWD/result/bin:$PATH`), build the
readonly example `checks/procfs-load.wat`, a `0.2.0` guest that draws
`load <n>`, against `strut/wit`:

```bash
wat=checks/procfs-load.wat; wit=strut/wit
wasm-tools component embed $wit --world widget-readonly $wat -o m.wasm
wasm-tools component new m.wasm -o load.wasm
strut --plugin-check load.wasm:readonly --max 192x32
```

`--plugin-check` also takes `--renders N` and `--preopen host[=guest]` (its
only grants); `--max` defaults to `256x32`. It prints imports, exports, the
tier verdict, policy, grants and frames.

| Exit | Meaning |
|---|---|
| 0 | ok |
| 1 | not a valid widget component |
| 2 | tier, grant or policy refusal |
| 3 | trap or deadline |
| 4 | `init` returned an error |
| 64 | usage |

Load it with `{"name": "load", "path": "~/load.wasm", "tier": "readonly",
"preopen": []}` in `plugins`. The smallest guest is
`strut/test-fixtures/pure.wat`, a `0.1.0` `widget-pure` guest. Build it with
`wit=strut/test-fixtures/wit-0.1.0`, which links to `strut/wit/frozen/`, and
`--world widget-pure`.

| Implemented | Not implemented |
|---|---|
| `init`, `poll-interval-ms`, `render`, `handle(tick)` | `enter`, `leave`, `motion`, `button`: never sent; a slot has no click target |
| tiers, preopens, `procfs`, policy, deadline, retry | fuel limit, memory limit |

### agentui

The agent view ([The agent view](#the-agent-view)) has three parts here: the
compositor's scratch slot, the `agentui` client (binary `agentica-ui`, app id
`agentica`) and two NixOS modules. The agent backend is a separate project,
not part of this repository; without it, `Super+A` shows the line "Agentic
workflow is not enabled". The client is `agentui/src/agentui/Main.scala` with
`SocketLink.scala`, plus `agentui/resources/scala-native/agentui_helpers.c`
(and `ffi/AgentUi.scala`) for the clipboard. Its layout is
`core.chat.ChatWindow`.

**Compositor side.** `ScratchSlot(window, shown, restoreFocus, claimant)`
holds one window outside every workspace.

- `ScratchHandler.claim` admits only the pid spawned from `agentui.command`,
  or without it the pid in `$XDG_RUNTIME_DIR/agentica/ui.pid`, read at each
  map: a regular file (not a symlink) owned by swc's uid and not group- or
  other-writable. Another `agentica` window tiles normally.
- `ScratchHandler.toggle` shows or hides the view; an empty slot shows the
  "not enabled" line.
- `chordWhileShown` makes workspace, output and launcher chords hide the
  view first. Window chords do nothing.
- A lock hides the view and sends SIGHUP to its pid.

**The client** is a strutlib toplevel with three flags: `--font 8x16|16x32`,
`--pid-file <path>` (its directory must exist, and swc reads only
`$XDG_RUNTIME_DIR/agentica/ui.pid`) and `--dump-text` (the text runs to
stderr on SIGUSR1). SIGUSR2 re-reads `/etc/swc/agentui.json`, overlaid by
the overrides file's `agentui` object. On SIGHUP (the lock) it wipes its
transcript and cancels a pending query when `wipeOnLock` is true (default).

**Backend socket.** The window connects to
`$XDG_RUNTIME_DIR/agentica/agent.sock` and retries every 2 s. The protocol in
`core/src/core/ipc/AgentProtocol.scala` is newline-delimited JSON with a
`type` field:

1. On each connect the window sends `hello`, `open`, `connectors` and
   `sessions`.
2. It holds the first `query` until the backend answers the `open` with
   `opened`, `done` or `error`.
3. Then it sends `query` and `cancel`. The backend answers `text`, `tool` and
   `result`, then `done` or `error` for the query id. The `hello` answer
   enables the optional messages listed in that file.

`checks/fake-agent.sh` is a stand-in backend that answers `open`.

### nix

#### nix package build

`nix/package.nix` builds the binaries purely. Mill cannot download inside the
Nix sandbox, so the build has two phases:

1. `millDeps`, a *fixed-output derivation* (network allowed, result checked
   against `outputHash`), runs a full `nativeLink`; it keeps the coursier cache.
2. `mkBin` runs `mill --no-server <module>.nativeLink` offline on that cache
   and installs `out/<module>/nativeLink.dest/out` as `$out/bin/<name>`.

Both phases copy the sibling inputs to `$NIX_BUILD_TOP`, beside the source.
The JDK is `pkgs.jdk25`, because kyo's macros need it; the flake overrides
nixpkgs' `mill` with it. Any change to the dependency set needs a new
`outputHash`: a version or a new dependency in `deps/Dependencies.mill` or a
`mvnDeps` of `build.mill`, the `build.mill` header, Mill, the JDK or the
nixpkgs pin. A stale hash fails offline with `UnknownHostException`
([the dependency recipe](#recipe-change-a-dependency-version)).

#### nix module desktopConfig

`nixosModules.desktopConfig` turns options under `swc.desktop` into
`/etc/swc/config.json`. Each configuration key `k`
([Configuration](#configuration)) has the option `swc.desktop.k`, for example
`swc.desktop.keyboard.xkb.layout`. The `strut` and `agentui` objects have no
option.

| Option | Default | Meaning |
|---|---|---|
| `enable` | `false` | generate the files and units below |
| `package` | none, required | the compositor package; the module does not read it |
| `swcmsgPackage` | none, required | validates the file and sends reloads |
| `user` | none, required | the user that runs swc |
| `watchOverrides.enable` | `false` | run `swcmsg watch-config` as a user service |
| `guiOverlay.enable` | `true` | merge `guiOverlay.path` (default `/var/lib/swc/gui.json`) when it exists at evaluation; a flake build sees it only with `--impure`, else it is ignored without a warning; it never sets `ipcSockets` or `agent` |

The module writes all fourteen user keys, so device defaults and environment
variables never apply. Its own defaults: `pointer.accelProfile = "adaptive"`,
`pointer.accelSpeed = 0.0`, `pointer.leftHanded = false`, `touchpad.tapping`
and `touchpad.disableWhileTyping` `true`, `cursor.theme = "Adwaita"`. It
writes `agent` and `ipcSockets` only when set. It generates:

- `/etc/swc/config.json`, validated by `swcmsg check-config` at build time;
- session variables `COMPOSITOR_IDLE_SECONDS`, `COMPOSITOR_SCREEN_OFF_SECONDS`,
  `COMPOSITOR_TERM`, `XCURSOR_THEME`, `XCURSOR_SIZE`;
- `services.libinput.enable = true`, with the touchpad values passed through;
- `systemd.services.swc-apply-live`: `swcmsg reload-config` after a switch;
- `systemd.user.services.swc-watch-config`, with `watchOverrides.enable`.

Both units use the first of `swc.sock`, `swc-ctl.sock`, `swc-ro.sock` granted
`control` or above, else neither is installed. It does not start swc.

#### nix modules agentui and agent

`nixosModules.agentui` (options `modules.swc.agentui.*`: `enable`, `package`,
`user`, `settings`, `overridable`, `hardening`, read-only `sessionStart`)
writes `/etc/swc/agentui.json` and the sandboxed user unit
`agentica-ui.service`. Put `sessionStart` in the shell script that starts swc,
before the line that `exec`s it. The unit expects swc's display at
`$XDG_RUNTIME_DIR/wayland-0`.

`nixosModules.agent` (`modules.swc.agent.*`) runs the socket-activated user
units `agentica-harness` and `agentica-modeld`. Its `package` must be the
backend's, so it cannot be enabled from this repository alone. It writes no
config: set `swc.desktop.agent = config.modules.swc.agent.swcConfig;`. In
both modules, `user` must be set to the login name of the session user.

### checks and vm

| Files | What |
|---|---|
| `checks/*.sh` | headless checks: most run built binaries on the headless backend with real clients and read pixels with `grim`; some run strut alone |
| `checks/*.nix` | NixOS VM checks (`pkgs.testers.runNixOSTest`) of the packaged binaries |
| `checks/*.c` | probe clients compiled with `cc`: `solid-client.c`, `popup-client.c`, `toplevel-props-client.c`, `deco-client.c`, `virtual-input-client.c`, `clipboard-set-client.c`, `security-context-client.c`, `dpms-transform-probe.c`, `ipc-raw-client.c` |
| `checks/fake-agent.sh` | a stand-in agent backend |
| `checks/count-region.py` | counts pixels of one colour in a PPM rectangle |
| `checks/procfs-load.wat` | a readonly WASM plugin |

A headless script that needs swc starts the built binary with
`SWC_HEADLESS_OUTPUTS=<n> WLR_RENDERER=pixman` in a fresh `XDG_RUNTIME_DIR`.
VM checks start swc as a tty1 service with a PAM session, or from a login
shell. `vm/interactive.nix` has no `strut`, `grim` or locker.

## Build from source

`build.mill` compiles three sibling repositories by source
([Repositories at build time](#repositories-at-build-time)). The development
shell brings the commit of each one that `flake.lock` pins, so one clone is
enough:

```bash
git clone https://github.com/tigidar/swc
cd swc && nix develop
```

To change a sibling, clone it beside `swc` (as `../swc-ipc`, `../pixfont` or
`../zipper`). Mill then compiles that directory in place of the pin.

The shell has Mill on JDK 25, clang, wlroots 0.19, wasmtime and wasm-tools.
Run Mill only inside it; `mill shutdown` stops a server started elsewhere.
`mill <module>.nativeLink` builds `compositor`, `swcmsg`, `strut` or
`agentui` into `out/<module>/nativeLink.dest/out`. `mill strutlib.nativeLink`
proves strutlib links alone.

For each sibling that is cloned beside `swc`, the `Makefile` adds
`--override-input <name> path:<abs>/../<name>` to its `nix build` and
`nix run` calls (`NIX_SIBLINGS`; empty builds the pins in `flake.lock`).
`nix develop` needs none.
`make vm-check` passes `--max-jobs 1` (`VM_NIX_FLAGS=` lifts it): four
parallel native links need more than 13 GiB. `vm`, `vm-test`, `ipc-test`,
`multi-monitor-test` and `idle-lock-test` do not pass it.

<details>
<summary>Makefile targets</summary>

| Target | Does |
|---|---|
| `make compile` | `mill shutdown`, then `mill compositor.compile` |
| `make link` | `mill shutdown`, then `nativeLink` of compositor, swcmsg, strut, agentui |
| `make build` | `compile` and `link` |
| `make unit-test` | `mill shutdown`, then `mill core.jvm.test` |
| `make <check>` | `build`, then `checks/<check>.sh` in the dev shell |
| `make fixture` | the WASM test plugins into `out/wasm-fixtures/` |
| `make font-check` | pixfont's glyph test, run in `../pixfont`; skipped when pixfont is not cloned there |
| `make vm` | `build`, then the interactive VM |
| `make vm-test` | `build`, then `compositor-vm-test` |
| `make ipc-test` | `build`, then `ipc-test` |
| `make multi-monitor-test` | `build`, then `multi-monitor-test` |
| `make idle-lock-test` | `build`, then `idle-lock-test` |
| `make vm-check C=<name>` | one VM check, no Mill build |
| `make test` | JVM tests, most headless checks, `font-check`, two VM checks |
| `make clean` | remove `out/` |

</details>

## Test

Four layers, from the fastest to the most complete
([which one a change needs](#where-code-and-tests-go)):

1. **JVM tests** prove the pure logic and need only the JDK. All:
   `mill core.jvm.test` (more than 2,400 tests in about 150 suites). One:
   `mill core.jvm.test.testOnly core.chat.ChatWindowSpec`.
2. **Headless checks** prove the built binaries with real clients. They need
   `make build` and network. One: `make popup-test`. Most: `make test`.
3. **NixOS VM checks** prove packages and modules in a VM; they need QEMU (KVM
   is much faster). One: `nix build .#checks.x86_64-linux.ipc-test -L`; all:
   `nix flake check`.
4. **The interactive VM**, for a look by hand: `nix run .#vm`
   ([Try it in a VM](#try-it-in-a-vm)).

<details>
<summary>Headless checks by area</summary>

| Area | Targets |
|---|---|
| Windows and outputs | `popup-test`, `toplevel-props-test`, `window-rules-test`, `reap-test`, `output-content-test`, `usable-area-test`, `session-lock-test`, `virtual-input-test`, `typed-text-canary-test` |
| IPC | `ipc-hardening-test`, `subscribe-test`, `ipc-tiers-test`, `ipc-alarm-test`, `ipc-grants-test`, `apply-live-names-test` |
| Agent view | `chat-test`, `agent-test`, `agent-view-test`, `agentica-window-test`, `agentui-config-test` |
| strut and strutlib | `strut-loop-test`, `strutlib-toplevel-test`, `strut-config-test`, `strut-addrs-test`, `strut-net-test`, `strut-probe-test`, `strut-seat-test`, `strut-clock-rendered-test`, `strut-clock-format-test`, `strut-sensor-widgets-rendered-test`, `strut-net-widget-rendered-test`, `strut-cpu-widget-rendered-test`, `strut-disk-widget-rendered-test`, `widget-config-test`, `strut-status-test`, `strut-status-ro-test`, `strut-click-test`, `strut-config-popup-test` |
| WASM plugins | `wasm-spike-test`, `plugin-check-test`, `policy-test` |

</details>

<details>
<summary>VM checks by area</summary>

| Area | Checks |
|---|---|
| Compositor | `compositor-vm-test` (`checks/compositor-test.nix`), `multi-monitor-test`, `vt-release-test`, `idle-lock-test`, `decorations-test`, `focus-cue-test`, `security-context-test` |
| Input | `keyboard-test`, `keyboard-hotunplug-test`, `keyboard-config-test`, `pointer-config-test`, `cursor-config-test` |
| Configuration and modules | `overrides-test`, `live-tunables-test`, `config-validate-test`, `window-rules-vm-test`, `ipc-sockets-module-test` |
| IPC | `ipc-test` |
| Agent view | `agent-vm-test`, `agentica-window-vm-test`, `agentui-unit-vm-test` |
| strut | `strut-test`, `strut-signal-test`, `strut-config-packaged-test`, `super-b-toggle-test`, `strut-pointer-bound-test`, `strut-workspace-widget-test`, `strut-autohide-reveal-test`, `strut-pointer-click-test`, `strut-memory-suffix-rendered-test`, `strut-wasm-spike-packaged-test`, `strut-procfs-plugin-rendered-test` |

</details>

## Contribute

### Workflow

Open an issue before a large change. One topic per pull request. The pull
request states which tests ran. Contributions are licensed under Apache-2.0,
the license of the repository.

1. Clone swc, and the sibling that you change if there is one
   ([Build from source](#build-from-source)).
2. In `nix develop`, run `mill core.jvm.test` for a green start.
3. Change the code with its test.
4. Run the JVM tests, then the checks of the area you touched.

### Where code and tests go

A decision is pure code in `core` with a JVM test. The native modules only
translate events and effects. A new domain concern gets its own handler in
`core/src/core/state/`. wlroots struct fields are read only in C. `-Werror`
fails the build on every warning, including a non-exhaustive match.

| Change | Test |
|---|---|
| pure logic in `core` | a suite in `core/test/src/core/<package>/` |
| behaviour that needs a real Wayland socket or real clients | a headless `checks/<name>.sh` with a Makefile target |
| behaviour that needs a seat, a DRM output, input devices, the packaged binary or a NixOS module | a VM check `checks/<name>.nix` wired into `flake.nix` |

### Recipes

#### Recipe: add a key binding

1. Add `b.bind(group, text)(chord)(action)` to `KeyBindingMap.default` in
   `core/src/core/input/KeyBinding.scala` (precedent `"Toggle panel"`).
2. Chord helpers `sup`, `supShift`, `supCtrl`, `supCtrlShift`, `bare` take the
   unshifted keysym; a key without a readable label goes into `KeyNames.named`.
3. Update the binding count asserted in `KeyBindingHelpSpec`.
4. Copy `TogglePanelSpec` (binding and help entry); `Super+S` updates itself.
5. Update the key list and the binding count under [Keybindings](#keybindings):
   the list is the output of `HelpText.lines` for the new table.

#### Recipe: add an action end to end

1. `case object Foo extends Action` in `KeyBinding.scala`, bound and handled
   in `KeyActionHandler.dispatch` like `ToggleOnTop`.
2. Logic in the owning handler as `Unit < (Var[CompositorState] &
   Emit[ShellEffect])`; a no-op emits nothing (`EventHandler.noOp`).
3. For wlroots, a `ShellEffect` case (precedent `SetStackLayer`) and its
   `executeEffect` arm; decide `SessionLockHandler.allowedWhileLocked`,
   `keyAction`, `ScratchHandler.allowedWhileShown` and `chordWhileShown`.
4. Test `KeyActionHandler.perform(Foo)` on `StateHarness` (precedents
   `TogglePanelSpec`, `OnTopChordSpec`); a check for the shell side.

#### Recipe: add a layout

1. A case with its IPC name in `LayoutKind`; its position is its cycle place.
2. Classify it in `isTile` (the master chords act only there).
3. Implement it in `WorkspaceLayout.arrange` over `MasterStackLayout.tiled`
   (precedent `Fair`); extend `WorkspaceLayout.raised` if needed.
4. Test: `WorkspaceLayoutSpec` (names), `LayoutCycleChordSpec` (cycle),
   `TileVariantsSpec` (`isTile` list), coverage like `FairLayoutSpec`.

#### Recipe: add a window-rule field

1. An `Option` field, default `None`, in `WindowRule` (`CompositorConfig.scala`).
2. Parse it in `WindowRulesConfig.entry` (copy `follow`); add it to
   `windowRuleEntry` in `ConfigKeys` and to `nix/modules/desktop-config.nix`.
3. Apply it in `WindowHandler.placeWindow`, or at first commit through a pure
   decision like `Decoration.modeFor`.
4. Test: `WindowRulesConfigSpec`, `WindowHandlerSpec`, `ConfigKeysSpec`,
   headless `window-rules-test`.

#### Recipe: add an IPC command end to end

1. In `swc-ipc`: an `IpcCommand` case (precedents `AgentToggle`,
   `ScreenCycle`), its wire name in `IpcCodec`, its tier in `Capability.of`.
2. In `swc-ipc`: tests in `CapabilitySpec`, `IpcCodecSpec` and
   `IpcCodecProps`, and a row in the command table of its `README.md`.
3. Merge the `swc-ipc` change first, then run `nix flake update swc-ipc` in
   swc and commit `flake.lock` (locally, with `swc-ipc` cloned beside swc,
   Mill and `NIX_SIBLINGS` build its working tree).
4. A case in `IpcDispatch.dispatch` (tests `IpcSpec`, `IpcGateSpec`); an
   effect-first reply joins `IpcServer.runLine` (precedent `GammaSet`).
5. A `buildJson` case in `swcmsg` through `IpcCodec.encodeCommand` (precedent
   `agent-toggle`) and a usage line; update [swcmsg](#swcmsg).
6. A headless step asserting the reply type (`checks/agent-view-test.sh`).

#### Recipe: add a configuration key end to end

1. Parse it in its section reader, one warning per bad value (precedent
   `colour` in `FocusCue.Config` and `FocusCue.parse`, with its known-key set;
   `ipcSockets` has one too).
2. Add it to `ConfigKeys.sections`; classify a new top-level key in
   `ConfigOverrides` (`ConfigOverridesSpec` fails until you do).
3. Join `ConfigReload`, `ConfigFile.readConfig` (precedent `readFocus`) and
   `reloadConfig`; an IPC-settable key goes through `LiveSettings`.
4. Use it where it acts and re-apply it on reload (precedent `FocusCues.scala`
   in the compositor); add the option in `nix/modules/desktop-config.nix`.
5. Test: `FocusCueSpec`, `DefaultTree` in `ConfigKeysSpec`,
   `LiveSettingsSpec` and `ConfigReloadSpec`, and a VM check like
   `checks/focus-cue-test.nix`.

#### Recipe: call wlroots (function, struct field, signal)

1. A function with pointers and scalars: a direct extern in `ffi/Wlroots.scala`
   (precedent `wlr_session_change_vt`).
2. A new library joins `build.mill` (`nativeLinkingOptions`,
   `nativeCompileOptions`), the devShell in `flake.nix`, and `ffiInputs` and
   `runtimeInputs` in `nix/package.nix`.
3. A field: a getter in `wlr_helpers.c`, declared in `ffi/Helpers.scala`
   (precedents `helper_output_get_scale`, `helper_output_current_mode`).
4. A signal: a getter of `&obj->events.<name>` (precedent
   `helper_xdg_toplevel_get_set_title`) and a non-capturing `CFuncPtr2` `val`
   registered with `Listeners.listen` (precedent `onToplevelMap`).
5. Remove listeners on destroy. A state change runs `EventHandler.run`,
   `commitState` and the effects, from the owning subsystem, not `Main.scala`.
   Test with a headless check (precedent `checks/popup-test.sh`).

#### Recipe: add a Wayland protocol global

1. Include its wlroots header in `wlr_helpers.c` (precedent
   `wlr_security_context_v1.h`). Generate a missing `*-protocol.h` with
   `wayland-scanner server-header` into
   `compositor/resources/scala-native/protocols/`.
2. Declare it in `ffi/Helpers.scala`; create it in `Main.initProtocols`, a
   privileged global behind a switch (precedent `SWC_VIRTUAL_INPUT`).
3. Wire its signals; hide it from sandboxes in `swc_sandbox_hidden` if needed.
4. A VM check (precedent `checks/security-context-test.nix`); a row in
   [Supported Wayland protocols](#supported-wayland-protocols).

#### Recipe: add a built-in panel widget

1. Parser and formatter (`compact`, `detailLines`, `fields`) in
   `core/src/core/sys/<family>/` (precedents `CpuStat`, `CpuFormat`).
2. A reader in `strut/src/strut/sys/` via `SysFile.read` (precedent `CpuReader`).
3. In `core/src/core/panel/WidgetConfig.scala`: a `WidgetKind` case and its
   entries in `WidgetKind.names` (missing, it compiles but throws),
   `.minIntervalMs`, `.fields`, `WidgetConfig.implementedKinds`, `.textOf`.
4. A field in `PanelState` (`core/src/core/panel/PanelView.scala`).
5. Poll the reader beside `cpuReader` in `strut/src/strut/Main.scala`; for
   `--probe`, `ProbeKinds`, a `case` in `probeAndExit`, a `probe<Family>AndExit`.
6. Test: like `core/test/src/core/sys/cpu/CpuSpec.scala`, `WidgetConfigSpec`,
   `checks/strut-probe-test.sh`, `checks/strut-cpu-widget-rendered-test.sh`.

#### Recipe: write and load a WASM plugin

1. Write the guest against `strut/wit/strut-widget.wit` within its tier
   (precedent `checks/procfs-load.wat`; `strut/test-fixtures/pure.wat` is a
   `0.1.0` guest against `strut/wit/frozen/`).
2. Build, check and load it as in [strut WASM plugins](#strut-wasm-plugins).
3. Test: a case in `checks/plugin-check-test.sh` (fixture in the `fixture`
   target), a slot like `checks/strut-procfs-plugin-rendered-test.nix`.
4. A contract change touches the WIT, `TierPolicy` and `TierPolicySpec`, the
   host imports (`strut/src/strut/plugin/ComponentImports.scala`,
   `strut_wasm.c`), `PluginHost` versions; old WITs stay in `strut/wit/frozen/`.

#### Recipe: build a Wayland client on strutlib

1. A Mill module like `agentui`: `moduleDeps = Seq(strutlib)`, strutlib's options.
2. `strut_connect()`, `helper_has_xdg_wm_base()`, `Surface.create` with a
   `Surface.Toplevel`, then `runLoop` calling `sync` and `present` (precedent
   `toplevelDemo` in `strut/src/strut/Main.scala`).
3. State and layout pure in `core` (precedent `ChatWindow`).
4. `mill <module>.nativeLink` in the Makefile's `link` target.
5. `mkBin` and the `millDeps` build line in `nix/package.nix`, a `packages`
   entry in `flake.nix`.
6. Test like `checks/strutlib-toplevel-test.sh`, with its Makefile target.

#### Recipe: add a headless check

1. Copy `checks/popup-test.sh`: binary check, temporary runtime directory,
   `SWC_HEADLESS_OUTPUTS=1 WLR_RENDERER=pixman`, a wait for `wayland-0`.
2. Outside tools go through the `tool()` helper of `checks/session-lock-test.sh`.
3. A target `<name>: build ## <one line>` running
   `$(NIX_SHELL) bash checks/<name>.sh`, in `.PHONY` (and `test`).
4. Run `make <name>`.

#### Recipe: add a VM check

1. `checks/<name>.nix` returns `pkgs.testers.runNixOSTest` (precedent
   `checks/security-context-test.nix`).
2. Start swc as in `checks/agentui-unit-vm-test.nix` (service) or
   `checks/idle-lock-test.nix` (login shell).
3. Wire it into `checks.${system}` in `flake.nix` and add its name to
   `VM_CHECKS` in the `Makefile`.
4. Run `make vm-check C=<name>`.

#### Recipe: change a dependency version

1. Libraries, Scala and Scala Native: `deps/Dependencies.mill`.
2. Toolchain (Mill, JDK, wlroots, wasmtime): `nix flake update nixpkgs`. Keep
   `.mill-version` and the `build.mill` header equal to `pkgs.mill`.
3. A wlroots minor renames `wlroots_0_19` in `flake.nix` and
   `nix/package.nix`, and the pkg-config name `wlroots-0.19` in `build.mill`
   and the `flake.nix` shellHook.
4. Set `outputHash = lib.fakeHash;` in `nix/package.nix`, run
   `nix build .#swcmsg`, paste the reported `sha256-…`, build again.
5. Test: `mill core.jvm.test`, `make test`, one VM check.

## Reference

### Supported Wayland protocols

| Protocol | Enables |
|---|---|
| `wl_compositor` v5, `wl_subcompositor` | surfaces and subsurfaces |
| `wl_shm`, `linux-dmabuf-v1` (v4, GPU renderer only) | client buffers (registered by `wlr_renderer_init_wl_display`) |
| `xdg-shell` (`xdg_wm_base` v3) | application windows and popup menus |
| `wl_seat` (`seat0`) | keyboard and pointer input |
| `wl_output`, `xdg-output-unstable-v1` | output names and positions (`grim -o <name>`) |
| `wl_data_device_manager` | clipboard, drag and drop |
| `primary-selection-unstable-v1` | middle-click paste |
| `wlr-layer-shell-unstable-v1` v4 | panels such as `strut`, docks, wallpapers |
| `wlr-screencopy-unstable-v1` | screenshots and recording: `grim`, `wf-recorder` |
| `wlr-gamma-control-unstable-v1` | colour-temperature tools |
| `pointer-constraints-unstable-v1` | pointer lock (lock only) |
| `relative-pointer-unstable-v1` | raw relative motion |
| `pointer-gestures-unstable-v1` | touchpad swipe, pinch and hold in clients |
| `xdg-activation-v1` | activation requests, which mark a window urgent |
| `ext-session-lock-v1` | screen lockers such as `swaylock` |
| `security-context-v1` | sandboxed clients lose the privileged globals |
| `xdg-decoration-unstable-v1` | server-side title bars, only with `decorations` on |
| `virtual-keyboard-unstable-v1`, `wlr-virtual-pointer-unstable-v1` | input injection for tests, only with `SWC_VIRTUAL_INPUT=1` |

Not supported: XWayland, `wlr-output-management`, `ext-idle-notify`,
`idle-inhibit`, `wlr-foreign-toplevel-management`, `wlr-data-control`,
`fractional-scale`, `viewporter`, `presentation-time`, `cursor-shape`,
`text-input`, `input-method`, `tablet`, `ext-image-copy-capture`, `drm-lease`.

### Versions

| Component | Version | Set in |
|---|---|---|
| Scala | 3.10.0 | `deps/Dependencies.mill` |
| Scala Native | 0.5.12 | `deps/Dependencies.mill` |
| Mill | 1.3.1 at the pin (`mill`) | `flake.lock` (nixpkgs); declared in `.mill-version` and the `build.mill` header |
| kyo-prelude | 1.0.0-RC7 | `deps/Dependencies.mill` |
| jsoniter-scala | 2.38.9 | `deps/Dependencies.mill` |
| munit | 1.3.4 | `deps/Dependencies.mill` |
| munit-scalacheck | 1.3.0 | `deps/Dependencies.mill` |
| JDK | 25 (`jdk25`; 25.0.4.1 at the pin) | `flake.nix` |
| wlroots | 0.19 (`wlroots_0_19`; 0.19.3 at the pin) | `flake.nix` and `nix/package.nix` |
| wayland | 1.26.0 at the pin | `flake.nix` |
| wasmtime | 50.0.0 at the pin | `flake.nix` and `nix/package.nix` |
| nixpkgs | `nixos-unstable`, pinned to `31ecbaca` | `flake.lock` |

### Related repositories

| Repository (compiled by source into `core`) | What swc uses |
|---|---|
| [swc-ipc](https://github.com/tigidar/swc-ipc) | the IPC protocol: commands, responses, codec, capability tiers |
| [pixfont](https://github.com/tigidar/pixfont) | Spleen bitmap glyph tables (16x32 and 8x16) and a pure blit |
| [zipper](https://github.com/tigidar/zipper) | a tree zipper, the cursor of the agent window's sidebar |

### License

swc is licensed under the Apache License 2.0 ([LICENSE.md](LICENSE.md)), as
are `swc-ipc`, `pixfont` and `zipper`. The binaries contain the Spleen glyph
data from pixfont, © 2018-2026 Frederic Cambus, under the BSD-2-Clause license
(`LICENSE.spleen` in the pixfont repository). A binary distribution must carry
that notice.
