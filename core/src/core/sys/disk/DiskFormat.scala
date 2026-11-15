package core.sys.disk

/**
 * The `disk` widget's compact and detail text, and the
 * `fields` map for the config format strings. Pure and total.
 *
 * Binary units, 1024-based, same convention as [[core.sys.mem.MemFormat]]:
 * a "part of whole" pair (used/size) shares one unit sized off the larger
 * of the two; `G` always keeps one decimal, `M`/`K` show one decimal only
 * below 10; an exact zero renders bare (`0`), no unit.
 */
object DiskFormat:

  /** The `/` mount; absent, the largest by size; no mounts at all → `None`. */
  private def rootOrLargest(us: List[Usage]): Option[Usage] =
    us.find(_.point == "/").orElse(if us.isEmpty then None else Some(us.maxBy(_.sizeBytes)))

  /** `/ 41%`; `disk --` when there is no filtered mount to show. */
  def compact(us: List[Usage]): String =
    rootOrLargest(us) match
      case None    => "disk --"
      case Some(u) => s"${u.point} ${DiskUsage.pct(u)}%"

  /** One line per mount, sorted by point: `<point>  <used>/<size> (<pct>%)`. */
  def detailLines(us: List[Usage]): List[String] =
    us.sortBy(_.point).map { u =>
      val (usedStr, sizeStr) = sizedPair(u.usedBytes, u.sizeBytes)
      s"${u.point}  $usedStr/$sizeStr (${DiskUsage.pct(u)}%)"
    }

  /** The format-string substitution keys, the root (or largest) mount; absent `us` → all zero. */
  def fields(us: List[Usage]): Map[String, String] =
    rootOrLargest(us) match
      case None => Map("pct" -> "0", "used" -> "0", "size" -> "0", "avail" -> "0")
      case Some(u) =>
        val (usedStr, sizeStr) = sizedPair(u.usedBytes, u.sizeBytes)
        Map(
          "pct"   -> DiskUsage.pct(u).toString,
          "used"  -> usedStr,
          "size"  -> sizeStr,
          "avail" -> sizeUnit(u.availBytes)
        )

  private def unitFor(bytes: Long): (String, Double) =
    if bytes >= 1024L * 1024 * 1024 then ("G", 1024.0 * 1024 * 1024)
    else if bytes >= 1024L * 1024 then ("M", 1024.0 * 1024)
    else ("K", 1024.0)

  private def formatValue(value: Double, unit: String): String =
    if unit == "G" || value < 10 then f"$value%.1f" else f"${math.round(value)}%d"

  /** A standalone value, its own unit, suffixed; exact zero renders bare. */
  private def sizeUnit(bytes: Long): String =
    if bytes == 0 then "0"
    else
      val (unit, divisor) = unitFor(bytes)
      s"${formatValue(bytes / divisor, unit)}$unit"

  /** A "part of whole" pair, one shared unit sized off the larger of the two, each suffixed; an exact-zero member still renders bare. */
  private def sizedPair(a: Long, b: Long): (String, String) =
    val (unit, divisor) = unitFor(math.max(a, b))
    def render(bytes: Long): String = if bytes == 0 then "0" else s"${formatValue(bytes / divisor, unit)}$unit"
    (render(a), render(b))
