package core.sys.netio

/**
 * The `netio` widget's compact and detail text, and the
 * `fields` map for the config format strings. Pure and total.
 *
 * Binary units, 1024-based, same convention as
 * [[core.sys.diskio.DiskIoFormat]]: `G` always keeps one decimal, `M`/`K`
 * show one decimal only below 10; an exact zero renders bare (`0`), no
 * unit.
 */
object NetIoFormat:

  /** `rx 1.2M tx 30K` (bytes per second, the chosen interface's rate); `None` -> empty. */
  def compact(r: Option[IfRate]): String =
    r match
      case None    => ""
      case Some(x) => s"rx ${sizeUnit(x.rxBps)} tx ${sizeUnit(x.txBps)}"

  /** One line per interface, `lo` excluded, sorted by name: `<iface>  rx <rate>/s  tx <rate>/s`. */
  def detailLines(rs: List[IfRate]): List[String] =
    rs.filter(_.iface != "lo").sortBy(_.iface).map { r =>
      s"${r.iface}  rx ${sizeUnit(r.rxBps)}/s  tx ${sizeUnit(r.txBps)}/s"
    }

  /** The format-string substitution keys for the chosen interface; `None` -> all zero, `iface` empty. */
  def fields(r: Option[IfRate]): Map[String, String] =
    r match
      case None => Map("rx" -> "0", "tx" -> "0", "iface" -> "")
      case Some(x) =>
        Map("rx" -> sizeUnit(x.rxBps), "tx" -> sizeUnit(x.txBps), "iface" -> x.iface)

  private def unitFor(bytes: Double): (String, Double) =
    if bytes >= 1024.0 * 1024 * 1024 then ("G", 1024.0 * 1024 * 1024)
    else if bytes >= 1024.0 * 1024 then ("M", 1024.0 * 1024)
    else ("K", 1024.0)

  private def formatValue(value: Double, unit: String): String =
    if unit == "G" || value < 10 then f"$value%.1f" else f"${math.round(value)}%d"

  private def sizeUnit(bytes: Double): String =
    if bytes <= 0 then "0"
    else
      val (unit, divisor) = unitFor(bytes)
      s"${formatValue(bytes / divisor, unit)}$unit"
