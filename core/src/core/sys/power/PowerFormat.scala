package core.sys.power

/**
 * The `power` widget's compact and detail text, and the
 * `fields` map for the config format strings. Pure and total.
 * The battery widget's detail may append [[detailLines]]'s battery lines
 * (its own compact is unchanged, design §7).
 */
object PowerFormat:

  /** `AC` when any system AC/USB source is online; else the discharging system battery's draw; no supply -> `""`. */
  def compact(ss: List[Supply]): String =
    if ss.isEmpty then ""
    else if PowerClass.acOnline(ss).contains(true) then "AC"
    else
      PowerClass.systemBatteries(ss)
        .find(_.status.contains("Discharging"))
        .flatMap(b => PowerMath.drawW(b).map(w => f"bat $w%.1f W"))
        .getOrElse("")

  /**
   * One line per AC/Mains adapter (`AC adapter ADP1 offline`), then per
   * system battery its status/draw/time-left line and (when known) a
   * health/cycles line, then one line per peripheral battery
   * (`mouse 40%`) and one per USB port (name, online, voltage).
   */
  def detailLines(ss: List[Supply]): List[String] =
    val acLines         = ss.filter(_.kind == SupplyType.Mains).map(acLine)
    val batteryLines     = PowerClass.systemBatteries(ss).flatMap(batteryLines_)
    val peripheralLines = PowerClass.peripherals(ss).map(peripheralLine)
    val portLines       = PowerClass.ports(ss).map(portLine)
    acLines ++ batteryLines ++ peripheralLines ++ portLines

  /** The format-string keys: `ac` (`"1"`/`"0"`), `watts`, `left` -- the first system battery's, else `"0"`/`""`. */
  def fields(ss: List[Supply]): Map[String, String] =
    val battery = PowerClass.systemBatteries(ss).headOption
    Map(
      "ac"    -> (if PowerClass.acOnline(ss).contains(true) then "1" else "0"),
      "watts" -> battery.flatMap(PowerMath.drawW).map(w => f"$w%.1f").getOrElse("0"),
      "left"  -> battery.flatMap(PowerMath.hoursLeft).map(hoursLabel).getOrElse("")
    )

  private def acLine(s: Supply): String =
    s"AC adapter ${s.name} ${if s.online.contains(true) then "online" else "offline"}"

  private def batteryLines_(s: Supply): List[String] =
    val drawPart = PowerMath.drawW(s).map(w => f" $w%.1f W").getOrElse("")
    val leftPart = PowerMath.hoursLeft(s).map(h => s", ${hoursLabel(h)} left").getOrElse("")
    val statusLine = s"${s.name} ${s.status.getOrElse("Unknown")}$drawPart$leftPart"
    val healthLine = (PowerMath.healthPct(s), s.cycles) match
      case (Some(h), Some(c)) => Some(s"${s.name} health $h%, $c cycles")
      case (Some(h), None)    => Some(s"${s.name} health $h%")
      case (None, Some(c))    => Some(s"${s.name} $c cycles")
      case (None, None)       => None
    statusLine :: healthLine.toList

  private def peripheralLine(s: Supply): String =
    s.capacityPct.map(p => s"${s.name} $p%").getOrElse(s.name)

  private def portLine(s: Supply): String =
    val onlineText  = if s.online.contains(true) then "online" else "offline"
    val voltageText = s.voltageNowUv.map(v => f" ${v / 1e6}%.2fV").getOrElse("")
    s"${s.name} $onlineText$voltageText"

  /** `6h12`: whole hours, then minutes zero-padded to 2 digits. */
  private def hoursLabel(hours: Double): String =
    val totalMin = math.round(hours * 60.0).toInt
    f"${totalMin / 60}h${totalMin % 60}%02d"
