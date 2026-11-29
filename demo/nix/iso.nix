{ config, lib, pkgs, modulesPath, ... }:
# The image: a hybrid ISO (BIOS + EFI) that `dd` writes to a USB stick and a VM
# boots as a CD. It copies itself to RAM at boot (`copytoram`); the stick can
# be pulled after the desktop appears, and nothing is written back to it.
{
  imports = [
    "${modulesPath}/installer/cd-dvd/iso-image.nix"
    "${modulesPath}/profiles/all-hardware.nix"
  ];

  nixpkgs.hostPlatform = "x86_64-linux";
  hardware.enableRedistributableFirmware = true;

  isoImage = {
    makeEfiBootable = true;
    makeBiosBootable = true;
    makeUsbBootable = true;
    volumeID = "SWC_DEMO";
    squashfsCompression = "zstd -Xcompression-level 12";
    appendToMenuLabel = " demo";
  };
  image.baseName = lib.mkForce "swc-demo";

  boot.kernelParams = [ "copytoram" ];
  boot.loader.timeout = lib.mkForce 5;

  # Second menu entry for hardware whose GPU driver fails: simpledrm + pixman.
  specialisation.safe-graphics.configuration = {
    boot.kernelParams = [ "nomodeset" ];
    demo.sessionEnv.WLR_RENDERER = "pixman";
    # Hardware cursor planes do not exist on simpledrm.
    demo.sessionEnv.WLR_NO_HARDWARE_CURSORS = "1";
  };
}
