package core.sys.diskio

/** One physical disk's rate between two samples. */
final case class Rate(name: String, readBps: Double, writeBps: Double, busyPct: Double)

/**
 * The delta between two [[DiskCounters]]
 * samples of the same physical disk set. Pure and total — the shell
 * (`strut.sys.DiskIoReader`) owns the two `/proc/diskstats` reads and the
 * elapsed time between them.
 */
object DiskRate:

  private val SectorBytes = 512L

  /**
   * Sectors are always 512 B regardless of the device's real block size
   * (`iostats.rst`). A name present in only one sample is omitted. Any of
   * the four counters decreasing between `a` and `b` (a counter wrap, or a
   * device swapped out from under the same name) omits that disk, same
   * rule as [[core.sys.cpu.CpuUsage.between]]. `dtMs <= 0` yields `Nil`.
   */
  def between(a: List[DiskCounters], b: List[DiskCounters], dtMs: Long): List[Rate] =
    if dtMs <= 0 then Nil
    else
      val byName = a.map(c => c.name -> c).toMap
      b.flatMap(bc => byName.get(bc.name).flatMap(ac => rate(ac, bc, dtMs)))

  private def rate(a: DiskCounters, b: DiskCounters, dtMs: Long): Option[Rate] =
    val decreased =
      b.readsDone < a.readsDone || b.sectorsRead < a.sectorsRead ||
        b.writesDone < a.writesDone || b.sectorsWritten < a.sectorsWritten ||
        b.ioMs < a.ioMs
    if decreased then None
    else
      val dtSec    = dtMs / 1000.0
      val readBps  = (b.sectorsRead - a.sectorsRead) * SectorBytes / dtSec
      val writeBps = (b.sectorsWritten - a.sectorsWritten) * SectorBytes / dtSec
      val busyPct  = clamp((b.ioMs - a.ioMs) * 100.0 / dtMs)
      Some(Rate(b.name, readBps, writeBps, busyPct))

  private def clamp(pct: Double): Double = math.max(0.0, math.min(100.0, pct))
