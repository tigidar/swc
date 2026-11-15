package core.sys.radio

/** `/sys/class/rfkill` `type` values (`ABI/stable/sysfs-class-rfkill`). */
enum RadioType:
  case Wlan, Bluetooth, Wwan, Nfc, Uwb, Gps, Fm, Other

/** One `/sys/class/rfkill/rfkill<index>` snapshot. */
final case class Kill(index: Int, kind: RadioType, name: String, soft: Boolean, hard: Boolean)

/**
 * Pure parser for one rfkill device's four attribute files, and the
 * per-type block aggregation. R1: a non-`rfkillN` directory name, or a
 * `soft`/`hard` body that is neither `0` nor `1` (including unreadable),
 * -> `None`, never thrown on.
 */
object Rfkill:

  private val DirRe = """^rfkill(\d+)$""".r

  private def typeOf(v: Option[String]): RadioType = v.map(_.trim) match
    case Some("wlan")      => RadioType.Wlan
    case Some("bluetooth") => RadioType.Bluetooth
    case Some("wwan")      => RadioType.Wwan
    case Some("nfc")       => RadioType.Nfc
    case Some("uwb")       => RadioType.Uwb
    case Some("gps")       => RadioType.Gps
    case Some("fm")        => RadioType.Fm
    case _                 => RadioType.Other

  private def bit(v: Option[String]): Option[Boolean] = v.map(_.trim) match
    case Some("0") => Some(false)
    case Some("1") => Some(true)
    case _         => None

  /**
   * `dir` must be exactly `rfkill<index>` (the ABI's directory naming); any
   * other name -> `None`. `name` must be a non-empty body; `soft`/`hard`
   * must each be exactly `0` or `1` -- missing or any other body fails the
   * whole entry rather than guessing a safety-relevant block state. `typ`
   * degrades to [[RadioType.Other]] on any unrecognised or missing body
   * (same shape as [[core.sys.light.Backlight.backlight]]'s `typeOf`).
   */
  def kill(dir: String, typ: Option[String], name: Option[String], soft: Option[String], hard: Option[String]): Option[Kill] =
    dir match
      case DirRe(idx) =>
        for
          n <- name.map(_.trim).filter(_.nonEmpty)
          s <- bit(soft)
          h <- bit(hard)
        yield Kill(idx.toInt, typeOf(typ), n, s, h)
      case _ => None

  /**
   * `None` when `ks` has no entry of type `t`; else whether **any** such
   * entry is soft- or hard-blocked (laptop: `ideapad_wlan` + `phy0`, both
   * `wlan`, the platform-switch + device-entry pair).
   */
  def blocked(ks: List[Kill], t: RadioType): Option[Boolean] =
    val matching = ks.filter(_.kind == t)
    if matching.isEmpty then None else Some(matching.exists(k => k.soft || k.hard))

  /** As [[blocked]], restricted to `hard` (the physical kill switch). */
  def hardBlocked(ks: List[Kill], t: RadioType): Option[Boolean] =
    val matching = ks.filter(_.kind == t)
    if matching.isEmpty then None else Some(matching.exists(_.hard))
