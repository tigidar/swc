package core.sys.diskio

/**
 * The `diskio` widget's compact and detail text, and the
 * `fields` map for the config format strings. Pure and total.
 *
 * Binary units, 1024-based, same convention as
 * [[core.sys.disk.DiskFormat]]/[[core.sys.mem.MemFormat]]: `G` always
 * keeps one decimal, `M`/`K` show one decimal only below 10; an exact
 * zero renders bare (`0`), no unit.
 */
object DiskIoFormat:

  /** `io r 1.2M w 300K` (summed over disks, bytes per second); `Nil` -> `io --`. */
  def compact(rs: List[Rate]): String =
    if rs.isEmpty then "io --"
    else s"io r ${sizeUnit(sum(rs)(_.readBps))} w ${sizeUnit(sum(rs)(_.writeBps))}"

  /** One line per disk, sorted by name: `<name>  r <rate>/s  w <rate>/s  busy <pct>%`. */
  def detailLines(rs: List[Rate]): List[String] =
    rs.sortBy(_.name).map { r =>
      s"${r.name}  r ${sizeUnit(r.readBps)}/s  w ${sizeUnit(r.writeBps)}/s  busy ${math.round(r.busyPct)}%"
    }

  /** The format-string substitution keys: `read`/`write` summed over disks, `busy` the busiest disk; `Nil` -> all zero. */
  def fields(rs: List[Rate]): Map[String, String] =
    if rs.isEmpty then Map("read" -> "0", "write" -> "0", "busy" -> "0")
    else
      Map(
        "read"  -> sizeUnit(sum(rs)(_.readBps)),
        "write" -> sizeUnit(sum(rs)(_.writeBps)),
        "busy"  -> math.round(rs.map(_.busyPct).max).toString
      )

  private def sum(rs: List[Rate])(f: Rate => Double): Double = rs.map(f).sum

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
