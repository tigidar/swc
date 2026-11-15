package core.sys.system

/**
 * One poll's view of the `system` family's
 * static-ish sources. Every field is absent-tolerant (R1) — an unreadable
 * source just leaves its field `None`, never faults the widget.
 */
final case class SystemInfo(
  hostname:       Option[String],
  kernel:         Option[String],
  osType:         Option[String],
  tainted:        Option[Long],
  bootId:         Option[String],
  os:             Option[String],
  vendor:         Option[String],
  product:        Option[String],
  productVersion: Option[String],
  bios:           Option[String],
  uptimeS:        Option[Double]
)

/** `/proc/sys/kernel/tainted`'s bits, `admin-guide/tainted-kernels.rst`. */
object Tainted:

  private val Names: Map[Int, String] = Map(
    0  -> "proprietary module",
    1  -> "forced load",
    2  -> "out of specification system",
    3  -> "forced unload",
    4  -> "machine check exception",
    5  -> "bad page",
    6  -> "userspace taint",
    7  -> "kernel died",
    8  -> "ACPI table overridden",
    9  -> "warning",
    10 -> "staging driver",
    11 -> "firmware workaround",
    12 -> "out-of-tree module",
    13 -> "unsigned module",
    14 -> "soft lockup",
    15 -> "livepatch",
    16 -> "auxiliary",
    17 -> "randstruct",
    18 -> "kunit test"
  )

  /** Every set bit's name, low to high; an undocumented bit reads as `bit N`. */
  def flags(bits: Long): List[String] =
    (0 until 64).filter(n => (bits & (1L << n)) != 0).map(n => Names.getOrElse(n, s"bit $n")).toList
