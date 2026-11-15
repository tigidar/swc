package strut.sys

import core.sys.diskio.{DiskCounters, DiskFilter, DiskRate, DiskStats, Rate}

/**
 * `/proc/diskstats` through [[SysFile]] every 2 s
 * (design §2 S9), physical disks only ([[DiskFilter.physical]]). `poll()`
 * is called every main tick ([[strut.Main.TickMs]], 1 Hz), same
 * "own cadence, gated internally" shape as [[strut.sys.DiskReader]] and
 * [[strut.sys.MemReader]] — `tickMs` is the real elapsed time assumed per
 * call, so a reader built with a different cadence (the `--probe diskio`
 * path, which drives `poll()` itself) passes its own.
 *
 * `hasDeviceLink` (`/sys/block/<name>/device` through [[SysFile.realpath]])
 * is cached per name — a syscall per disk per 2 s poll is wasteful, and
 * the classification of a given name never changes except when a device
 * is swapped out from under it. The cache is cleared on `force = true`
 * (`SIGUSR2`, the shared "re-check everything" signal, design §5); a name
 * not yet in the cache (a hot-plugged disk) is classified and cached on
 * first sight without waiting for a signal.
 */
final class DiskIoReader(tickMs: Int = DiskIoReader.DefaultTickMs):
  private var sinceLastMs: Long               = 0L
  private var prev: List[DiskCounters]        = Nil
  private var havePrev: Boolean               = false
  private var rates: List[Rate]               = Nil
  private var linkCache: Map[String, Boolean] = Map.empty
  private var first: Boolean                  = true

  def poll(force: Boolean = false): List[Rate] =
    sinceLastMs += tickMs
    if force then linkCache = Map.empty
    if first || force || sinceLastMs >= DiskIoReader.PollMs then
      first = false
      val dtMs = sinceLastMs
      sinceLastMs = 0
      refresh(dtMs)
    rates

  private def refresh(dtMs: Long): Unit =
    val cur = DiskFilter.physical(readCounters(), hasDeviceLink)
    if havePrev then rates = DiskRate.between(prev, cur, dtMs)
    prev = cur
    havePrev = true

  private def hasDeviceLink(name: String): Boolean =
    linkCache.get(name) match
      case Some(v) => v
      case None =>
        val v = SysFile.realpath(s"/sys/block/$name/device").isDefined
        linkCache = linkCache.updated(name, v)
        v

  private def readCounters(): List[DiskCounters] =
    SysFile.read("/proc/diskstats").map(DiskStats.parse).getOrElse(Nil)

object DiskIoReader:
  private val DefaultTickMs = 1000
  private val PollMs        = 2000
