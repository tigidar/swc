package core.sys.dev

/**
 * One connected USB device under
 * `/sys/bus/usb/devices/<bus>`. `bus` is the sysfs directory name
 * (`3-9`, `3-10.2`) — the device's port path, which is also the key the
 * hotplug diff runs over. `vendor`/`product` are the `idVendor`/`idProduct`
 * hex words, `cls` the `bDeviceClass` hex byte, `name` the `product`
 * string descriptor text.
 *
 * Choice (the AC's `display` falls back to `manufacturer`, which the AC's
 * field list does not carry): `manufacturer` is a trailing field with a
 * `None` default, so the five-field construction the AC names still works.
 */
final case class UsbDev(
  bus: String,
  vendor: String,
  product: String,
  cls: String,
  name: Option[String],
  manufacturer: Option[String] = None
)

/** Pure helpers over `/sys/bus/usb/devices` names and attributes. */
object Usb:

  // `<bus>-<port>[.<port>]*` — a device. Interfaces carry `:<cfg>.<if>`
  // (`3-9:1.0`, `1-0:1.0`) and root hubs are `usbN`; neither matches.
  private val DevicePattern = """\d+-\d+(\.\d+)*""".r

  def isDevice(dirName: String): Boolean = DevicePattern.matches(dirName)

  /** USB hub class (`bDeviceClass` 09): infrastructure, not a peripheral. */
  def isHub(d: UsbDev): Boolean = d.cls.trim.equalsIgnoreCase("09")

  /** `product` text, else `manufacturer`, else `vvvv:pppp`. Blank text counts as absent. */
  def display(d: UsbDev): String =
    d.name.map(_.trim).filter(_.nonEmpty)
      .orElse(d.manufacturer.map(_.trim).filter(_.nonEmpty))
      .getOrElse(s"${d.vendor.trim}:${d.product.trim}")

/** Hotplug by directory diff: two listings, no udev. */
object UsbDiff:

  /** `(added, removed)`: names only in `after`, names only in `before`. */
  def between(before: Set[String], after: Set[String]): (Set[String], Set[String]) =
    (after -- before, before -- after)
