package core.sys.cpu

import scala.math.BigDecimal.RoundingMode

/**
 * The cpu widget's compact and detail text, and the
 * `usage`/`load1`/`load5`/`load15`/`tasks`/`running` fields the
 * config format strings substitute. Pure and total.
 */
object CpuFormat:

  /** `cpu 12%` (integer, half-up); `cpu --` when there is no usage reading. */
  def compact(u: Option[CpuUsage]): String =
    u.flatMap(_.totalPct) match
      case Some(p) => s"cpu ${roundPct(p)}%"
      case None    => "cpu --"

  /**
   * `load 1.24 1.16 1.15`, `tasks 428 (1 running, 0 blocked)`, `forks/s 3`,
   * then one `cpu0  4%` line per core sorted by index. An absent input
   * drops the lines that need it: `tasks` needs both `l` (total, running)
   * and `s.procsBlocked`; `forks/s` needs `forksPerSec`.
   */
  def detailLines(
    u: Option[CpuUsage],
    l: Option[LoadAvg],
    s: Option[StatSample],
    forksPerSec: Option[Double]
  ): List[String] =
    val loadLine = l.map(la => s"load ${fmt2(la.l1)} ${fmt2(la.l5)} ${fmt2(la.l15)}")
    val tasksLine =
      for
        la      <- l
        ss      <- s
        blocked <- ss.procsBlocked
      yield s"tasks ${la.tasks} (${la.runnable} running, $blocked blocked)"
    val forksLine = forksPerSec.map(fps => s"forks/s ${roundPct(fps)}")
    val coreLines = u.toList.flatMap(_.perCore).sortBy(_._1).map { case (i, pct) => s"cpu$i  ${roundPct(pct)}%" }

    List(loadLine, tasksLine, forksLine).flatten ++ coreLines

  /** The format-string substitution keys; a key is present only when its input is. */
  def fields(u: Option[CpuUsage], l: Option[LoadAvg]): Map[String, String] =
    List(
      "usage"   -> u.flatMap(_.totalPct).map(p => roundPct(p).toString),
      "load1"   -> l.map(la => fmt2(la.l1)),
      "load5"   -> l.map(la => fmt2(la.l5)),
      "load15"  -> l.map(la => fmt2(la.l15)),
      "tasks"   -> l.map(_.tasks.toString),
      "running" -> l.map(_.runnable.toString)
    ).collect { case (k, Some(v)) => k -> v }.toMap

  private def fmt2(d: Double): String = f"$d%.2f"

  private def roundPct(d: Double): Long = BigDecimal(d).setScale(0, RoundingMode.HALF_UP).toLong
