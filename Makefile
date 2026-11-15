NIX_FLAGS ?=
# The sibling build roots are flake inputs pinned to a commit.
# Every nix build/run re-resolves them from the working tree instead of
# from the lock, so a sibling edit needs no commit and no relock, whether or not the
# caller sets NIX_FLAGS (the devShell never reads them). NIX_SIBLINGS= builds the pin.
# The directory that holds this repository and its sibling build roots.
SIBLING_ROOT := $(abspath $(CURDIR)/..)
# Only a sibling that is cloned there replaces its pin: with no clone, nix
# builds the commit in flake.lock, and build.mill reads the same commit
# from the path that the devShell exports.
NIX_SIBLINGS_DEFAULT := $(foreach n,swc-ipc pixfont zipper,$(if $(wildcard $(SIBLING_ROOT)/$(n)/.),--override-input $(n) path:$(SIBLING_ROOT)/$(n)))
NIX_SIBLINGS ?= $(NIX_SIBLINGS_DEFAULT)
NIX_SHELL := nix develop $(NIX_FLAGS) --command
NIX_BUILD := nix build $(NIX_FLAGS) $(NIX_SIBLINGS)
# vm-check/vm-suite build compositor + swcmsg + strut + agentui
# nativeLink derivations in parallel; four at once OOM-kills a 13 GiB host.
# Serialised by default; override on a larger host.
VM_NIX_FLAGS ?= --max-jobs 1

.PHONY: help compile link build build-all run-headless vm test unit-test popup-test virtual-input-test typed-text-canary-test toplevel-props-test window-rules-test agentica-window-test agentui-config-test session-lock-test reap-test output-content-test usable-area-test strut-loop-test strutlib-toplevel-test strut-config-test strut-addrs-test strut-net-test strut-probe-test strut-seat-test strut-clock-rendered-test strut-clock-format-test strut-sensor-widgets-rendered-test strut-net-widget-rendered-test strut-cpu-widget-rendered-test strut-disk-widget-rendered-test widget-config-test strut-status-test strut-status-ro-test strut-click-test strut-config-popup-test fixture wasm-spike-test plugin-test plugin-check-test strut-plugin-slot-rendered-test plugin-tier-test policy-test wit-sync-check chat-test agent-view-test agent-test ipc-hardening-test subscribe-test ipc-tiers-test workspace-range-test ipc-alarm-test ipc-grants-test apply-live-names-test font-check vm-test ipc-test multi-monitor-test idle-lock-test vm-check vm-suite clean

help: ## Show available targets
	@grep -E '^[a-zA-Z_-]+:.*?## .*$$' $(MAKEFILE_LIST) | \
		awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-15s\033[0m %s\n", $$1, $$2}'
	@printf "  \033[36m%-15s\033[0m %s\n" "NIX_FLAGS" 'NIX_FLAGS="--no-write-lock-file --override-input <input> path:<dir>"'
	@printf "  \033[36m%-15s\033[0m %s\n" "NIX_SIBLINGS" '$(NIX_SIBLINGS_DEFAULT) (default, appended to every nix build/run)'
	@printf "  \033[36m%-15s\033[0m %s\n" "VM_NIX_FLAGS" 'VM_NIX_FLAGS="--max-jobs 1" (default); make VM_NIX_FLAGS= vm-check … to lift it'

compile: ## Scala compilation
	$(NIX_SHELL) bash -c "mill shutdown 2>/dev/null; mill compositor.compile"

link: ## LLVM native linking (compositor + swcmsg + strut + agentui, each compiling strutlib's C)
	$(NIX_SHELL) bash -c "mill shutdown 2>/dev/null; mill compositor.nativeLink; mill swcmsg.nativeLink; mill strut.nativeLink; mill agentui.nativeLink"

build: compile link ## Compile + link

run-headless: build ## Run compositor headless (no display needed)
	XDG_RUNTIME_DIR=$$(mktemp -d) WLR_BACKENDS=headless WLR_RENDERER=pixman \
		./out/compositor/nativeLink.dest/out

vm: build ## Launch interactive VM with QEMU
	nix run $(NIX_FLAGS) $(NIX_SIBLINGS) --impure .#vm

unit-test: ## Run pure-core JVM tests (fast, no C deps)
	$(NIX_SHELL) bash -c "mill shutdown 2>/dev/null; mill core.jvm.test"

popup-test: build ## Headless check that xdg_popups (menus, right-click) map
	$(NIX_SHELL) bash checks/popup-test.sh

virtual-input-test: build ## Headless check that SWC_VIRTUAL_INPUT=1 lets wtype/wlrctl drive a client's keyboard and pointer, and the globals are absent without it
	$(NIX_SHELL) bash checks/virtual-input-test.sh

typed-text-canary-test: build ## Headless check that typed text reaches no log: Zq7canary typed into a client, the launcher and the agent view (submitted); swc (WLR_LOG=debug), strut and agentica-ui output holds neither the marker, keycode=/keysym=, nor its key codes in sequence
	$(NIX_SHELL) bash checks/typed-text-canary-test.sh

toplevel-props-test: build ## Headless check that list-windows shows the app id set before map and the title/app id set after it
	$(NIX_SHELL) bash checks/toplevel-props-test.sh

window-rules-test: build ## Headless check that windowRules is sourced from config and that `follow` switches the target output to the rule's workspace on map
	$(NIX_SHELL) bash checks/window-rules-test.sh

agentica-window-test: build ## Headless check that the agentica window (agentui) maps with app id agentica on workspace 2 via a window rule, paints its sidebar, exits 0 on SIGTERM
	$(NIX_SHELL) bash checks/agentica-window-test.sh

agentui-config-test: build ## Headless check of the agentica window's settings: overrides.json's agentui font 8x16 halves the sidebar's pixel run (start + SIGUSR2), a bad edit keeps it, overridable [] locks the key with a warning
	$(NIX_SHELL) bash checks/agentui-config-test.sh

session-lock-test: build ## Headless ext-session-lock-v1 check with swaylock
	$(NIX_SHELL) bash checks/session-lock-test.sh

reap-test: build ## Headless check that spawned clients never stay <defunct>
	$(NIX_SHELL) bash checks/reap-test.sh

output-content-test: build ## Headless check that each output shows its own layout region (2 outputs)
	$(NIX_SHELL) bash checks/output-content-test.sh

usable-area-test: build ## Headless check that usableArea/geometry over IPC track a layer-shell exclusive zone
	$(NIX_SHELL) bash checks/usable-area-test.sh

strut-loop-test: build ## Headless check of strut's poll loop: 1Hz tick, SIGUSR1/SIGUSR2 self-pipe, display hang-up
	$(NIX_SHELL) bash checks/strut-loop-test.sh

strutlib-toplevel-test: build ## Headless check of strutlib's xdg toplevel: strut --toplevel-demo maps (app id, geometry, grim fill), resizes on retile, exits 0 on close-focused and SIGTERM
	$(NIX_SHELL) bash checks/strutlib-toplevel-test.sh

strut-config-test: build ## Headless check that strut reads $$XDG_CONFIG_HOME/strut/config.json, CLI overrides it
	$(NIX_SHELL) bash checks/strut-config-test.sh

strut-addrs-test: build ## Headless check that strut --list-addrs walks getifaddrs(3), no compositor needed
	$(NIX_SHELL) bash checks/strut-addrs-test.sh

strut-net-test: build ## Headless check that strut --print-net assembles the network widget's line, no compositor needed
	$(NIX_SHELL) bash checks/strut-net-test.sh

strut-probe-test: build ## Headless check that strut --probe <kind> prints each widget family's lines, no compositor needed
	$(NIX_SHELL) bash checks/strut-probe-test.sh

strut-seat-test: build ## Headless check that strut binds wl_seat/wl_pointer and --log-pointer logs events
	$(NIX_SHELL) bash checks/strut-seat-test.sh

strut-clock-rendered-test: build ## Headless check that strut's clock and accent line reach grim on HEADLESS-1
	$(NIX_SHELL) bash checks/strut-clock-rendered-test.sh

strut-clock-format-test: build ## Headless check that clock_format reaches the clock slot: seconds repaint, %H:%M steady, bad format warns once
	$(NIX_SHELL) bash checks/strut-clock-format-test.sh

strut-sensor-widgets-rendered-test: build ## Headless check that the memory slot reaches grim on HEADLESS-1, as wide as `strut --probe memory`
	$(NIX_SHELL) bash checks/strut-sensor-widgets-rendered-test.sh

strut-net-widget-rendered-test: build ## Headless check that the net slot reaches grim on HEADLESS-1, as wide as `strut --print-net`
	$(NIX_SHELL) bash checks/strut-net-widget-rendered-test.sh

strut-cpu-widget-rendered-test: build ## Headless check that the cpu slot reaches grim on HEADLESS-1 with a `cpu N%` reading, not `cpu --`
	$(NIX_SHELL) bash checks/strut-cpu-widget-rendered-test.sh

strut-disk-widget-rendered-test: build ## Headless check that the disk slot reaches grim on HEADLESS-1, as wide as `strut --probe disk`
	$(NIX_SHELL) bash checks/strut-disk-widget-rendered-test.sh

widget-config-test: build ## Headless check that SIGUSR2 hot-applies a new widgets[] list: cpu-only swaps to clock-only on screen
	$(NIX_SHELL) bash checks/widget-config-test.sh

strut-status-test: build ## Headless check that strut's workspace widget follows swc's subscribe feed
	$(NIX_SHELL) bash checks/strut-status-test.sh

strut-status-ro-test: build ## Headless check that strut subscribes on swc-ro.sock only
	$(NIX_SHELL) bash checks/strut-status-ro-test.sh

strut-click-test: build ## Headless check of strut's click targets: workspace click switches swc, thermal popup opens/closes, hover repaints one widget
	$(NIX_SHELL) bash checks/strut-click-test.sh

strut-config-popup-test: build ## Headless check of strut's config popup: gear opens it, Escape closes, keyboard edit + apply moves the panel and saves the strut section of overrides.json, SIGUSR2 re-reads
	$(NIX_SHELL) bash checks/strut-config-popup-test.sh

# WAT → core module with the WIT embedded → component. wasm-tools
# only, no Scala toolchain; outputs under out/ (gitignored). The
# WAT fixtures are `strut:widget@0.1.0` components, embedded against the frozen
# snapshot (strut/test-fixtures/wit-0.1.0 → strut/wit/frozen), not the live 0.2.0.
FIXTURES := strut/test-fixtures
FIXTURE_OUT := out/wasm-fixtures

fixture: ## Build the WASM plugin fixture components into out/wasm-fixtures
	$(NIX_SHELL) bash -c 'set -e; mkdir -p $(FIXTURE_OUT); \
	  for f in pure spin init-err; do \
	    wasm-tools component embed $(FIXTURES)/wit-0.1.0 --world widget-pure $(FIXTURES)/$$f.wat -o $(FIXTURE_OUT)/$$f.core.wasm; \
	    wasm-tools component new $(FIXTURE_OUT)/$$f.core.wasm -o $(FIXTURE_OUT)/$$f.wasm; \
	  done; \
	  wasm-tools component embed $(FIXTURES)/needs-cli-wit --world needs-cli $(FIXTURES)/needs-cli.wat -o $(FIXTURE_OUT)/needs-cli.core.wasm; \
	  wasm-tools component new $(FIXTURE_OUT)/needs-cli.core.wasm -o $(FIXTURE_OUT)/needs-cli.wasm; \
	  wasm-tools component embed $(FIXTURES)/no-render-wit --world no-render $(FIXTURES)/no-render.wat -o $(FIXTURE_OUT)/no-render.core.wasm; \
	  wasm-tools component new $(FIXTURE_OUT)/no-render.core.wasm -o $(FIXTURE_OUT)/no-render.wasm; \
	  wasm-tools component embed $(FIXTURES)/wit-0.1.0 --world widget-net $(FIXTURES)/net.wat -o $(FIXTURE_OUT)/net.core.wasm; \
	  wasm-tools component new $(FIXTURE_OUT)/net.core.wasm -o $(FIXTURE_OUT)/net.wasm'

wasm-spike-test: build fixture ## Headless: strut --wasm-spike on the 3 fixtures exits 0 / 2 / 3
	$(NIX_SHELL) bash checks/wasm-spike-test.sh

# The SDK's Clock (built by ../strut-widget-example's own
# toolchain, design §7) — not in `make test`; exits 77 when it is missing.
CLOCK_WASM ?= $(SIBLING_ROOT)/strut-widget-example/target/scala-3.8.3-RC1-wasm.4/strut-widget-example-fastopt/main.wasm

# The SDK's Load (`@0.2.0`, readonly, the `procfs` import).
LOAD_WASM ?= $(SIBLING_ROOT)/strut-widget-example/load/target/scala-3.8.3-RC1-wasm.4/strut-widget-example-load-fastopt/main.wasm

plugin-test: build fixture ## Headless: Clock (@0.1.0) as a strut plugin slot, spin's deadline → failed → dead, recycle_after, Load (@0.2.0) through procfs and refused by policy (needs the SDK's Clock and Load)
	$(NIX_SHELL) env CLOCK_WASM=$(CLOCK_WASM) LOAD_WASM=$(LOAD_WASM) bash checks/plugin-test.sh

plugin-check-test: build fixture ## Headless: strut --plugin-check exit codes 0-4 on the fixtures; the SDK Clock half skips (77) without CLOCK_WASM
	$(NIX_SHELL) env CLOCK_WASM=$(CLOCK_WASM) bash checks/plugin-check-test.sh

strut-plugin-slot-rendered-test: build fixture ## Headless: the SDK Clock's plugin slot in grim (tick text, ticks change only its slot) and a dead spin's '!spin' placeholder in the error colour (needs the SDK's Clock, exit 77 without)
	$(NIX_SHELL) env CLOCK_WASM=$(CLOCK_WASM) bash checks/strut-plugin-slot-rendered-test.sh

# The SDK's Thermal (readonly tier), its own toolchain.
THERMAL_WASM ?= $(SIBLING_ROOT)/strut-widget-example/thermal/target/scala-3.8.3-RC1-wasm.4/strut-widget-example-thermal-fastopt/main.wasm

plugin-tier-test: build fixture ## Headless: readonly/net tiers — Thermal under a fake-sysfs preopen, tier and preopen refusals, the real /sys default vs. /sys/class/thermal errno 63, a readonly panel slot (needs the SDK's Thermal, exit 77 without)
	$(NIX_SHELL) env THERMAL_WASM=$(THERMAL_WASM) bash checks/plugin-tier-test.sh

policy-test: build fixture ## Headless: the admin policy cap over a plugin's preopen ask — no file leaves it unchanged, a cap drops the out-of-cap grant with one warning
	$(NIX_SHELL) bash checks/policy-test.sh

wit-sync-check: ## Non-hermetic: strut/wit/strut-widget.wit and the frozen snapshots are byte-identical to the SDK's
	diff -u strut/wit/strut-widget.wit ../strut-widget-example/wit/strut-widget.wit
	diff -u strut/wit/frozen/strut-widget@0.1.0.wit ../strut-widget-example/wit/frozen/strut-widget@0.1.0.wit

chat-test: build ## Headless check that the agent chat overlay renders the echo answer
	$(NIX_SHELL) bash checks/chat-test.sh

agent-view-test: build ## Headless check of the scratch slot: agentui.command spawned and claimed by pid, agent-toggle over the usable area and back with focus restored, the empty-slot overlay line, an app_id impostor tiled, ui.pid trust, Super+A and keyboard focus
	$(NIX_SHELL) bash checks/agent-view-test.sh

agent-test: build ## Headless check of the agent supervisor with checks/fake-agent.sh: on-demand spawn, reply rendered, undecodable line, kill -9 reported + reaped + respawn, SIGTERM on shutdown
	$(NIX_SHELL) bash checks/agent-test.sh

ipc-hardening-test: build ## Headless check of IPC socket mode and the readLine desync fix
	$(NIX_SHELL) bash checks/ipc-hardening-test.sh

subscribe-test: build ## Headless check that `subscribe` pushes a status frame on change
	$(NIX_SHELL) bash checks/subscribe-test.sh

ipc-tiers-test: build ## Headless check of IPC capability tiers and the tier envelope
	$(NIX_SHELL) bash checks/ipc-tiers-test.sh

workspace-range-test: build ## Headless check that a workspace number outside 1-9 over swc-ctl.sock gets err and the compositor keeps answering; check-config rejects a window rule's workspace 10
	$(NIX_SHELL) bash checks/workspace-range-test.sh

ipc-alarm-test: build ## Headless check that IPC denials are logged and pushed as alarm frames
	$(NIX_SHELL) bash checks/ipc-alarm-test.sh

ipc-grants-test: build ## Headless check that ipcSockets config sets socket tiers and can make spawn unreachable
	$(NIX_SHELL) bash checks/ipc-grants-test.sh

apply-live-names-test: build ## Check swc-apply-live's $$SWCMSG calls name real swcmsg subcommands
	$(NIX_SHELL) bash checks/apply-live-names-test.sh

# The Spleen tables live in ../pixfont (compiled by source into core);
# its GlyphPresenceSuite asserts the Latin-1 glyphs strut needs (Æ Ø Å æ ø å ° A)
# and the Box Drawing corners. Non-hermetic: runs in the sibling build root,
# and is skipped when that clone is absent.
font-check: ## Check the pixfont Spleen tables have the Latin-1 glyphs strut needs
	@if [ -d ../pixfont ]; then \
	  cd ../pixfont && nix develop --command mill --no-daemon font.jvm.test.testOnly pixfont.GlyphPresenceSuite; \
	else \
	  echo "font-check: SKIP — pixfont is not cloned beside this repository; its glyph suite runs in its own repository"; \
	fi

vm-test: build ## Run NixOS VM compositor test
	nix build $(NIX_FLAGS) $(NIX_SIBLINGS) --impure .#checks.x86_64-linux.compositor-vm-test --print-build-logs

ipc-test: build ## Run NixOS VM IPC integration test
	nix build $(NIX_FLAGS) $(NIX_SIBLINGS) --impure .#checks.x86_64-linux.ipc-test --print-build-logs

multi-monitor-test: build ## Run NixOS VM multi-monitor test (2 outputs)
	nix build $(NIX_FLAGS) $(NIX_SIBLINGS) --impure .#checks.x86_64-linux.multi-monitor-test --print-build-logs

idle-lock-test: build ## Run NixOS VM idle auto-lock (exit-to-getty) test
	nix build $(NIX_FLAGS) $(NIX_SIBLINGS) --impure .#checks.x86_64-linux.idle-lock-test --print-build-logs

# Every NixOS VM check in flake.nix `checks`. A VM gate ticket runs them one
# $(NIX_BUILD) call (each < 600 s on the desktop; 27–123 s on 2026-10-20).
VM_CHECKS := compositor-vm-test ipc-test multi-monitor-test keyboard-test keyboard-hotunplug-test idle-lock-test strut-test strut-signal-test strut-config-packaged-test super-b-toggle-test strut-pointer-bound-test strut-workspace-widget-test strut-wasm-spike-packaged-test strut-autohide-reveal-test strut-pointer-click-test strut-memory-suffix-rendered-test strut-procfs-plugin-rendered-test overrides-test agent-vm-test agent-unit-vm-test agentui-unit-vm-test agentica-window-vm-test decorations-test focus-cue-test vt-release-test window-rules-vm-test live-tunables-test keyboard-config-test pointer-config-test cursor-config-test config-validate-test security-context-test ipc-sockets-module-test

vm-check: ## Build one NixOS VM check: make vm-check C=<name> (no Mill build needed)
	@test -n "$(C)" || { echo "usage: make vm-check C=<check>  ($(VM_CHECKS))"; exit 2; }
	$(NIX_BUILD) $(VM_NIX_FLAGS) --no-link -L .#checks.x86_64-linux.$(C)

vm-suite: ## Build every check in VM_CHECKS, one after another, and print rc + seconds per check
	@rc=0; for c in $(VM_CHECKS); do t0=$$(date +%s); \
	  if $(NIX_BUILD) $(VM_NIX_FLAGS) --no-link .#checks.x86_64-linux.$$c >/dev/null 2>&1; then r=0; else r=1; rc=1; fi; \
	  echo "vm-suite $$c rc=$$r $$(( $$(date +%s)-t0 ))s"; done; exit $$rc

test: unit-test popup-test typed-text-canary-test window-rules-test agentica-window-test usable-area-test strut-loop-test strutlib-toplevel-test strut-config-test strut-addrs-test strut-net-test strut-probe-test strut-seat-test strut-clock-rendered-test strut-clock-format-test strut-sensor-widgets-rendered-test strut-net-widget-rendered-test strut-cpu-widget-rendered-test strut-disk-widget-rendered-test widget-config-test strut-status-test strut-status-ro-test strut-click-test strut-config-popup-test wasm-spike-test plugin-check-test policy-test chat-test agent-test subscribe-test ipc-tiers-test workspace-range-test ipc-alarm-test ipc-grants-test apply-live-names-test font-check vm-test ipc-test ## Run all tests

clean: ## Remove build artifacts
	rm -rf out
