package core.sys.hwmon

/** `/sys/class/hwmon/hwmonN` channel kinds. */
enum ChanKind:
  case Temp, Fan, In, Curr, Power, Energy

/** One channel's reading; `label`/`max`/`crit` are whichever sibling files exist. */
final case class Channel(
  kind:  ChanKind,
  index: Int,
  label: Option[String],
  value: Long,
  max:   Option[Long],
  crit:  Option[Long]
)

/** One `hwmonN` directory: its sysfs `name`, the realpath of its `device` link (mirror filtering), and its channels. */
final case class Chip(dir: String, name: String, devicePath: Option[String], channels: List[Channel])

/**
 * Pure parser for one `hwmonN` directory's attribute files (`ABI/testing/sysfs-class-hwmon`,
 * `hwmon/sysfs-interface.rst`). R1: an unreadable or non-integer body omits
 * that channel, never throws; `*_fault == 1` or `*_enable == 0` drops it.
 */
object Hwmon:

  private val Prefixes: Map[String, ChanKind] =
    Map("temp" -> ChanKind.Temp, "fan" -> ChanKind.Fan, "in" -> ChanKind.In,
      "curr" -> ChanKind.Curr, "power" -> ChanKind.Power, "energy" -> ChanKind.Energy)

  private val FileRe = """^([a-z]+)(\d+)_(.+)$""".r

  /** `fan2_input` -> `(Fan, 2, "input")`; an unknown prefix (`pwm1`, `intrusion0_alarm`) -> `None`. */
  def channelFile(file: String): Option[(ChanKind, Int, String)] =
    file match
      case FileRe(prefix, idx, suffix) =>
        for
          kind <- Prefixes.get(prefix)
          i    <- idx.toIntOption
        yield (kind, i, suffix)
      case _ => None

  /**
   * Assemble one chip's [[Channel]]s from its directory's attribute bodies
   * (keyed by file name, `None` when that file was unreadable). A channel
   * exists only when its `_input` body parses as an integer; `_fault == 1`
   * or `_enable == 0` drops it (R1).
   */
  def chip(dir: String, name: String, devicePath: Option[String], bodies: Map[String, Option[String]]): Chip =
    val byChannel = bodies.toList
      .flatMap { case (file, body) => channelFile(file).map { case (k, i, suffix) => (k, i, suffix, body) } }
      .groupBy { case (k, i, _, _) => (k, i) }

    val channels = byChannel.toList.flatMap { case ((kind, index), entries) =>
      def valueOf(suffix: String): Option[String] =
        entries.find(_._3 == suffix).flatMap(_._4).map(_.trim)
      def longOf(suffix: String): Option[Long] = valueOf(suffix).flatMap(_.toLongOption)

      val faulted  = longOf("fault").contains(1L)
      val disabled = longOf("enable").contains(0L)
      if faulted || disabled then None
      else longOf("input").map(v => Channel(kind, index, valueOf("label"), v, longOf("max"), longOf("crit")))
    }.sortBy(c => (c.kind.ordinal, c.index))

    Chip(dir, name, devicePath, channels)

/**
 * Drop mirrors of the power-supply and thermal-zone
 * families (design §2 S11 — the laptop's `ADP1`, `BAT0`, both `ucsi_source_psy_*`
 * and `acpitz` are already shown by those families), and chips left with no
 * surviving channel (an unreadable sole `_input`, e.g. the laptop's `iwlwifi_1`).
 */
object HwmonFilter:

  def real(chips: List[Chip]): List[Chip] =
    chips
      .filterNot(c => c.devicePath.exists(p => p.contains("/power_supply/") || p.contains("/thermal/thermal_zone")))
      .filter(_.channels.nonEmpty)
