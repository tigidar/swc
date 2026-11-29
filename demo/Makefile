# swc demo: build a live ISO that runs the swc suite from RAM (testing only).
#   make iso        build the ISO, link it as ./swc-demo.iso
#   make vm         build the ISO if needed, boot it in QEMU
#   make usb DEV=/dev/sdX   write the ISO to a USB stick (asks to confirm)
# The first build compiles swc, swcmsg, strut and agentui (Scala Native): it
# takes a while and about 13 GiB of RAM at its peak.

# The checkout one directory up replaces swc's github input: a local edit is
# built without a commit. `make SWC=` builds github:tigidar/swc instead.
SWC ?= path:$(abspath $(CURDIR)/..)
NIX_FLAGS ?= --no-write-lock-file $(if $(SWC),--override-input swc $(SWC))

ISO := swc-demo.iso
VM_MEM ?= 4096
VM_CPUS ?= 2
DEV ?=

.PHONY: help iso vm usb check clean

help: ## Show the targets
	@grep -E '^[a-z-]+:.*?## .*$$' $(MAKEFILE_LIST) | \
		awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-8s\033[0m %s\n", $$1, $$2}'

iso: $(ISO) ## Build the ISO (./swc-demo.iso)

# Always ask nix (it is the cache); the link is cheap to refresh.
.PHONY: $(ISO)
$(ISO):
	nix build $(NIX_FLAGS) --out-link .iso-result .#iso
	ln -sf "$$(ls $$(readlink -f .iso-result)/iso/*.iso)" $(ISO)
	@ls -lhL $(ISO)

vm: $(ISO) ## Boot the ISO in QEMU (VM_MEM=4096 VM_CPUS=2)
	qemu-system-x86_64 $(if $(wildcard /dev/kvm),-enable-kvm -cpu host,) \
		-m $(VM_MEM) -smp $(VM_CPUS) \
		-device virtio-vga -display gtk \
		-device qemu-xhci -device usb-kbd -device usb-tablet \
		-nic user,model=virtio-net-pci \
		-cdrom $(ISO) -boot d

usb: $(ISO) ## Write the ISO to a stick: make usb DEV=/dev/sdX
	./write-usb.sh $(ISO) $(DEV)

check: ## Evaluate the image (fast, builds nothing)
	nix eval $(NIX_FLAGS) --raw .#nixosConfigurations.demo.config.system.build.toplevel.drvPath
	@echo

clean: ## Remove the ISO link
	rm -f $(ISO) .iso-result
