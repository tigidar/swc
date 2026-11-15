package core.sys.dev

/** The PCI base classes the `usb` detail counts by name. */
enum PciClass:
  case Display, Network, Storage, Multimedia, SerialBus, Bridge, Other

/**
 * Pure helpers over `/sys/bus/pci/devices/<addr>/class` (`0x030000`): the
 * top byte of the 24-bit class code is the base class.
 */
object Pci:

  /** `None` only when `hex` is not a hex number; an unlisted base class is `Other`. */
  def classOf(hex: String): Option[PciClass] =
    val digits = hex.trim.stripPrefix("0x").stripPrefix("0X")
    if digits.isEmpty || digits.length > 8 || !digits.forall(c => Character.digit(c, 16) >= 0) then None
    else
      val base = (java.lang.Long.parseLong(digits, 16) >> 16) & 0xff
      Some(base match
        case 0x03 => PciClass.Display
        case 0x02 => PciClass.Network
        case 0x01 => PciClass.Storage
        case 0x04 => PciClass.Multimedia
        case 0x0c => PciClass.SerialBus
        case 0x06 => PciClass.Bridge
        case _    => PciClass.Other)

  def counts(classes: List[PciClass]): Map[PciClass, Int] =
    classes.groupMapReduce(identity)(_ => 1)(_ + _)
