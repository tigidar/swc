package strut.sys

import core.sys.cpu.{CpuFormat, CpuStat, CpuUsage, LoadAvg, StatSample}

/**
 * `/proc/stat` + `/proc/loadavg` through [[SysFile]],
 * keeping the previous [[StatSample]] so each 1 s tick can
 * compute a [[CpuUsage]] delta. Forks/s is this reader's own derived
 * rate — `processes` is a cumulative counter, not a per-sample value.
 */
final class CpuReader:
  private var previous: Option[StatSample] = None
  private var previousForks: Option[Long]  = None

  /** Reads both files, advances the kept sample, and returns the usage + load this tick renders. */
  def poll(): CpuReader.Reading =
    val stat = SysFile.read("/proc/stat").flatMap(CpuStat.parse)
    val load = SysFile.read("/proc/loadavg").flatMap(LoadAvg.parse)

    val usage = for prev <- previous; cur <- stat yield CpuUsage.between(prev, cur)
    val forksPerSec = for prev <- previousForks; cur <- stat.flatMap(_.forks) if cur >= prev
      yield (cur - prev).toDouble / (CpuReader.PollSeconds)

    previous = stat.orElse(previous)
    previousForks = stat.flatMap(_.forks).orElse(previousForks)

    CpuReader.Reading(usage, load, stat, forksPerSec)

object CpuReader:
  /** The reader's own poll cadence — matches [[strut.Main.TickMs]] (1 s). */
  private val PollSeconds = 1.0

  final case class Reading(
    usage: Option[CpuUsage],
    load: Option[LoadAvg],
    sample: Option[StatSample],
    forksPerSec: Option[Double]
  ):
    def compact: String = CpuFormat.compact(usage)
    /** The `{field}` values the panel's cpu format substitutes. */
    def fields: Map[String, String] = CpuFormat.fields(usage, load)
    def detailLines: List[String] = CpuFormat.detailLines(usage, load, sample, forksPerSec)
