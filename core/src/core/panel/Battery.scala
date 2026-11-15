package core.panel

/** Charging state as reported by `/sys/class/power_supply/<BAT>/status`. */
enum BatteryStatus:
  case Charging, Discharging, Full, NotCharging, Unknown

/**
 * One battery reading. `capacityPct = None` covers both the absent-battery
 * case (desktops have no `BAT*` directory) and an unreadable or
 * non-integer `capacity` file (R1 discipline) — the shell cannot tell them
 * apart and this model does not need to.
 */
final case class BatteryReading(capacityPct: Option[Int], status: BatteryStatus)

/**
 * The battery widget's classifier and formatter —
 * `/sys/class/power_supply/<BAT>/{capacity,status}`. Reading sysfs (and
 * finding the `BAT*` directory, or finding none) is the imperative shell's
 * job; this is pure and total.
 */
object Battery:

  val NoBattery: BatteryReading = BatteryReading(None, BatteryStatus.Unknown)

  /** `capacityBody`/`statusBody` are the two files' raw text, `None` when unreadable or the battery is absent. */
  def reading(capacityBody: Option[String], statusBody: Option[String]): BatteryReading =
    BatteryReading(parseCapacity(capacityBody), parseStatus(statusBody))

  private def parseCapacity(body: Option[String]): Option[Int] =
    body.map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption).filter(p => p >= 0 && p <= 100)

  private def parseStatus(body: Option[String]): BatteryStatus =
    body.map(_.trim) match
      case Some("Charging")     => BatteryStatus.Charging
      case Some("Discharging")  => BatteryStatus.Discharging
      case Some("Full")         => BatteryStatus.Full
      case Some("Not charging") => BatteryStatus.NotCharging
      case _                    => BatteryStatus.Unknown

  /** `87%`, `+` suffix while charging, `=` when full; no battery (absent or unreadable) is `no battery`. */
  def compact(r: BatteryReading): String =
    r.capacityPct match
      case None => "no battery"
      case Some(p) =>
        val suffix = r.status match
          case BatteryStatus.Charging => "+"
          case BatteryStatus.Full     => "="
          case _                      => ""
        s"$p%$suffix"
