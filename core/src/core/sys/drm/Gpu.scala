package core.sys.drm

/**
 * One `/sys/class/drm/card<N>/device` snapshot (design §2 S15/S16). `hwmon`
 * is the card's own hwmon chip directory name (`hwmonN`), when its driver
 * registers one — `None` for integrated i915 and for the NVIDIA proprietary
 * driver (design §3: no hwmon, no generic GPU attribute either way).
 */
final case class Gpu(
  card:     String,
  vendorId: Int,
  deviceId: Int,
  driver:   Option[String],
  bootVga:  Boolean,
  runtime:  Option[String],
  hwmon:    Option[String]
)

object Gpu:

  /** `ABI/testing/sysfs-bus-pci` vendor id -> name; an unlisted id shows its hex instead. */
  def vendorName(id: Int): String = id & 0xFFFF match
    case 0x8086 => "Intel"
    case 0x1002 => "AMD"
    case 0x10de => "NVIDIA"
    case 0x1af4 => "virtio"
    case 0x1234 => "QEMU"
    case other  => f"$other%04x"
