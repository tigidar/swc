package core.sys.hwmon

/** Per-kind unit conversion and display naming. Pure and total. */
object HwmonUnits:

  /** The raw sysfs units (`hwmon/sysfs-interface.rst`) rendered for a bar/detail line. */
  def display(c: Channel): String = c.kind match
    case ChanKind.Temp   => s"${math.round(c.value / 1000.0)}°C"
    case ChanKind.Fan    => s"${c.value} rpm"
    case ChanKind.In     => f"${c.value / 1000.0}%.2f V"
    case ChanKind.Curr   => f"${c.value / 1000.0}%.2f A"
    case ChanKind.Power  => f"${c.value / 1_000_000.0}%.1f W"
    case ChanKind.Energy => f"${c.value / 1_000_000_000.0}%.1f kJ"

  /** The channel's label, else `<kind><index>` (`fan1`). */
  def name(c: Channel): String = c.label.getOrElse(s"${kindName(c.kind)}${c.index}")

  private def kindName(k: ChanKind): String = k match
    case ChanKind.Temp   => "temp"
    case ChanKind.Fan    => "fan"
    case ChanKind.In     => "in"
    case ChanKind.Curr   => "curr"
    case ChanKind.Power  => "power"
    case ChanKind.Energy => "energy"
