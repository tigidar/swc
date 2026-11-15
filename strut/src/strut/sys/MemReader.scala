package strut.sys

import core.sys.mem.{MemFormat, MemInfo, MemSummary, SwapDev, Swaps}

/**
 * `/proc/meminfo` and `/proc/swaps` through [[SysFile]],
 * each on its own cadence (design §2 S5 2 s, S6 5 s) — decoupled from the
 * panel's shared, configurable `sensorPollMs`. `poll()` is called every
 * main tick ([[strut.Main.TickMs]], 1 Hz); it re-reads a source only once
 * that source's own interval has elapsed since its last read, otherwise
 * returns the previous [[MemReader.Reading]] untouched. Both sources are
 * read on the first call, same "no delta needed" precedent as
 * [[CpuFreqReader]] — `MemAvailable`/`/proc/swaps` are already
 * instantaneous readings, not counters.
 */
final class MemReader(tickMs: Int = MemReader.DefaultTickMs):
  private var memElapsedMs  = 0
  private var swapElapsedMs = 0
  private var summary: Option[MemSummary] = None
  private var swaps: List[SwapDev]        = Nil
  private var first                       = true

  def poll(): MemReader.Reading =
    if first then
      first = false
      summary = readMemInfo()
      swaps = readSwaps()
    else
      memElapsedMs += tickMs
      if memElapsedMs >= MemReader.MemPollMs then
        memElapsedMs = 0
        summary = readMemInfo()

      swapElapsedMs += tickMs
      if swapElapsedMs >= MemReader.SwapPollMs then
        swapElapsedMs = 0
        swaps = readSwaps()

    MemReader.Reading(summary, swaps)

  private def readMemInfo(): Option[MemSummary] =
    SysFile.read("/proc/meminfo").map(MemInfo.parse).flatMap(MemInfo.summary)

  private def readSwaps(): List[SwapDev] =
    SysFile.read("/proc/swaps").map(Swaps.parse).getOrElse(Nil)

object MemReader:
  private val DefaultTickMs = 1000
  private val MemPollMs     = 2000
  private val SwapPollMs    = 5000

  final case class Reading(summary: Option[MemSummary], swaps: List[SwapDev]):
    /** The swap suffix the `memory` widget appends to its compact reading; `""` without a reading or without swap. */
    def compactSuffix: String = summary.fold("")(MemFormat.compactSuffix)
    def detailLines: List[String] = summary.fold(List.empty[String])(MemFormat.detailLines(_, swaps))
    /** The `{field}` values the panel's memory format substitutes; empty without a reading. */
    def fields: Map[String, String] = summary.fold(Map.empty[String, String])(MemFormat.fields)
