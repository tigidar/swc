package core.sys.mem

/**
 * The `memory` widget's swap suffix and detail lines,
 * and its `fields` map for the format strings. Pure and total.
 *
 * Binary units, 1024-based: a "part of whole" pair (used/total, a swap
 * device's used/size, zswap/zswapped) shares one unit sized off the
 * larger of the two, so `0.3G`/`8.0G` read together rather than mixing
 * `M`/`G`; a standalone value (available, buffers/cache, shmem, dirty,
 * writeback) picks its own. Within a unit, `G` always keeps one decimal
 * (`2.0G`, `15.1G`) since it is the scale memory sizes normally fall in;
 * `M`/`K` show one decimal only below 10 (`1.7M`, else `183M`); an exact
 * zero renders bare (`0`), no unit. [[compactSuffix]] additionally strips
 * a trailing `.0` to keep the compact line short (`8G`, not `8.0G`).
 */
object MemFormat:

  /** ` swap 0.3/8G` when `swapTotalKb > 0` (`core.panel.Memory`'s compact appends it), else `""`. */
  def compactSuffix(s: MemSummary): String =
    if s.swapTotalKb <= 0 then ""
    else
      val used             = s.swapTotalKb - s.swapFreeKb
      val (unit, divisor) = unitFor(math.max(used, s.swapTotalKb))
      def numeral(kb: Long): String = if kb == 0 then "0" else trimZero(formatValue(kb / divisor, unit))
      s" swap ${numeral(used)}/${numeral(s.swapTotalKb)}$unit"

  /**
   * `used`/`available`/`buffers+cache`/`shmem`/`dirty`+`writeback`/`zswap`
   * (each only when its keys exist; `buffers+cache` needs
   * [[MemSummary.buffersCacheKb]]) then one line per swap device.
   */
  def detailLines(s: MemSummary, swaps: List[SwapDev]): List[String] =
    val pct    = usedPct(s)
    val usedKb = s.totalKb - s.availableKb
    val (usedStr, totalStr) = sizedPair(usedKb, s.totalKb)

    val usedLine     = Some(s"used $usedStr of $totalStr ($pct%)")
    val availLine    = Some(s"available ${sizeUnit(s.availableKb)}")
    val bufCacheLine = s.buffersCacheKb.map(kb => s"buffers/cache ${sizeUnit(kb)}")
    val shmemLine    = s.shmemKb.map(kb => s"shmem ${sizeUnit(kb)}")
    val dirtyWritebackLine =
      for d <- s.dirtyKb; w <- s.writebackKb yield s"dirty ${sizeUnit(d)}  writeback ${sizeUnit(w)}"
    val zswapLine =
      for z <- s.zswapKb; zd <- s.zswappedKb yield
        val (zStr, zdStr) = sizedPair(z, zd)
        s"zswap $zStr ($zdStr stored)"
    val swapLines = swaps.map { dev =>
      val (usedDevStr, sizeDevStr) = sizedPair(dev.usedKb, dev.sizeKb)
      s"${dev.path} ${dev.kind} $usedDevStr/$sizeDevStr prio ${dev.priority}"
    }

    List(usedLine, availLine, bufCacheLine, shmemLine, dirtyWritebackLine, zswapLine).flatten ++ swapLines

  /** The format-string substitution keys. Always present — every field of [[MemSummary]] it reads is non-optional. */
  def fields(s: MemSummary): Map[String, String] =
    val (usedStr, totalStr)         = sizedPair(s.totalKb - s.availableKb, s.totalKb)
    val (swapUsedStr, swapTotalStr) = sizedPair(s.swapTotalKb - s.swapFreeKb, s.swapTotalKb)
    Map(
      "used"       -> usedStr,
      "total"      -> totalStr,
      "pct"        -> usedPct(s).toString,
      "swap_used"  -> swapUsedStr,
      "swap_total" -> swapTotalStr
    )

  /** `MemTotal − MemAvailable` as a percentage, clamped `0..100`; `0` when `totalKb <= 0` (no division by zero). */
  private def usedPct(s: MemSummary): Int =
    if s.totalKb <= 0 then 0
    else math.min(100, math.max(0, math.round((s.totalKb - s.availableKb) * 100.0 / s.totalKb).toInt))

  private def unitFor(kb: Long): (String, Double) =
    if kb >= 1024L * 1024L then ("G", 1024.0 * 1024.0)
    else if kb >= 1024L then ("M", 1024.0)
    else ("K", 1.0)

  private def formatValue(value: Double, unit: String): String =
    if unit == "G" || value < 10 then f"$value%.1f" else f"${math.round(value)}%d"

  /** A standalone value, its own unit, suffixed; exact zero renders bare. */
  private def sizeUnit(kb: Long): String =
    if kb == 0 then "0"
    else
      val (unit, divisor) = unitFor(kb)
      s"${formatValue(kb / divisor, unit)}$unit"

  /** A "part of whole" pair, one shared unit sized off the larger of the two, each suffixed; an exact-zero member still renders bare. */
  private def sizedPair(a: Long, b: Long): (String, String) =
    val (unit, divisor) = unitFor(math.max(a, b))
    def render(kb: Long): String = if kb == 0 then "0" else s"${formatValue(kb / divisor, unit)}$unit"
    (render(a), render(b))

  private def trimZero(s: String): String =
    if s.endsWith(".0") then s.dropRight(2) else s
