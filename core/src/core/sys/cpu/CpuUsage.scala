package core.sys.cpu

/**
 * Utilisation between two [[StatSample]]s, as percentages in `0..100`.
 * `totalPct = None` when the aggregate delta is degenerate (see
 * [[CpuUsage.between]]); a core missing from either sample (hotplug) is
 * simply absent from `perCore`, never `0%`.
 */
final case class CpuUsage(totalPct: Option[Double], perCore: List[(Int, Double)])

/** The usage delta over two `/proc/stat` samples. */
object CpuUsage:

  /**
   * Busy = Δtotal − Δ(idle + iowait) (the `top`/`htop` convention: iowait
   * counts as idle, steal counts as busy). A core
   * present in only one sample is omitted. Any negative delta (a counter
   * that wrapped or a sample pair taken out of order) or `Δtotal = 0`
   * (`between(s, s)`) yields `None` for that entry; every other result is
   * clamped to `0..100`.
   */
  def between(a: StatSample, b: StatSample): CpuUsage =
    val coreIds = (a.cores.keySet & b.cores.keySet).toList.sorted
    CpuUsage(
      pct(a.total, b.total),
      coreIds.flatMap(i => pct(a.cores(i), b.cores(i)).map(i -> _)))

  private def sum(t: CpuTimes): Long =
    t.user + t.nice + t.system + t.idle + t.iowait + t.irq + t.softirq + t.steal

  private def pct(a: CpuTimes, b: CpuTimes): Option[Double] =
    val dTotal = sum(b) - sum(a)
    val dIdle  = (b.idle + b.iowait) - (a.idle + a.iowait)
    if dTotal <= 0 || dIdle < 0 then None
    else Some(clamp((dTotal - dIdle) * 100.0 / dTotal))

  private def clamp(pct: Double): Double = math.max(0.0, math.min(100.0, pct))
