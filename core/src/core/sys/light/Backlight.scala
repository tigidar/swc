package core.sys.light

/** `/sys/class/backlight` device `type` values. */
enum BlType:
  case Firmware, Platform, Raw, Other

/** One `/sys/class/backlight/<name>` snapshot (`ABI/stable/sysfs-class-backlight`). */
final case class Backlight(name: String, kind: BlType, actual: Long, max: Long, powerOn: Boolean)

/**
 * Pure parser for one backlight device's four attribute files. R1: `max == 0`
 * or any non-integer body -> `None`, never thrown on.
 */
object Backlight:

  private def typeOf(v: Option[String]): BlType = v.map(_.trim) match
    case Some("firmware") => BlType.Firmware
    case Some("platform") => BlType.Platform
    case Some("raw")      => BlType.Raw
    case _                => BlType.Other

  /**
   * `bl_power != 0` -> `powerOn = false` (`ABI/stable/sysfs-class-backlight`:
   * 0 is always "on", other values are driver-defined "off" levels, so any
   * non-zero body (including an absent/unreadable file, treated as `0`) is
   * never treated as off unless the body actually says so).
   */
  def backlight(
    name:    String,
    typ:     Option[String],
    actual:  Option[String],
    max:     Option[String],
    blPower: Option[String]
  ): Option[Backlight] =
    for
      a <- actual.map(_.trim).flatMap(_.toLongOption)
      m <- max.map(_.trim).flatMap(_.toLongOption)
      if m != 0L
    yield
      val powerOn = blPower.map(_.trim).flatMap(_.toLongOption).forall(_ == 0L)
      Backlight(name, typeOf(typ), a, m, powerOn)

  /**
   * Several devices -> prefer `firmware` > `platform` > `raw` (the backlight
   * ABI's guidance); ties by name. [[BlType]]'s declaration order is exactly
   * this preference order, so its `ordinal` is the sort key.
   */
  def choose(bs: List[Backlight]): Option[Backlight] =
    if bs.isEmpty then None
    else Some(bs.minBy(b => (b.kind.ordinal, b.name)))

  /** Rounded half-up percentage; `max == 0` cannot occur (see [[backlight]]). */
  def pct(b: Backlight): Int =
    math.round(b.actual.toDouble * 100.0 / b.max.toDouble).toInt
