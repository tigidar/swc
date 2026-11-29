#!/usr/bin/env bash
# Write the ISO to a USB stick.   ./write-usb.sh swc-demo.iso /dev/sdX
# Refuses a device that is mounted, not a whole disk, or neither removable nor
# on USB, and asks for the device name again before it writes.
set -euo pipefail
img=${1:?usage: ./write-usb.sh swc-demo.iso /dev/sdX}
dev=${2:?usage: ./write-usb.sh swc-demo.iso /dev/sdX  (make usb DEV=/dev/sdX)}

[ -r "$img" ] || { echo "write-usb: $img not found (make iso)" >&2; exit 2; }
[ -b "$dev" ] || { echo "write-usb: $dev is not a block device" >&2; exit 2; }
name=$(basename "$dev")
[ "$(lsblk -dno TYPE "$dev")" = disk ] || { echo "write-usb: $dev is not a whole disk" >&2; exit 2; }
[ "$(cat "/sys/block/$name/removable" 2>/dev/null || echo 0)" = 1 ] \
  || [ "$(lsblk -dno TRAN "$dev")" = usb ] \
  || { echo "write-usb: $dev is neither removable nor on USB" >&2; exit 2; }
if lsblk -no MOUNTPOINTS "$dev" | grep -q .; then
  echo "write-usb: $dev has mounted partitions" >&2; exit 2
fi

lsblk -o NAME,SIZE,MODEL,TRAN "$dev"
echo "write $(basename "$(readlink -f "$img")") ($(du -hL "$img" | cut -f1)) to $dev — ALL DATA ON IT IS LOST."
read -r -p "Type the device name again to confirm: " again
[ "$again" = "$dev" ] || { echo "write-usb: no match, nothing written" >&2; exit 1; }
sudo dd if="$img" of="$dev" bs=4M conv=fsync oflag=direct status=progress
sync
echo "write-usb: done — boot the stick (UEFI or BIOS), pick 'swc demo'"
