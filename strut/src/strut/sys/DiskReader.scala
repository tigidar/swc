package strut.sys

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import core.sys.disk.{DiskUsage, Mount, MountFilter, MountInfo, Usage}

/** `strut_statvfs` (`strut_statvfs.c`) — see [[DiskReader]]'s Choice note for why this binds directly instead of `scala.scalanative.posix.sys.statvfs`. */
@extern
private object DiskFfi:
  def strut_statvfs(path: CString, out: Ptr[CUnsignedLong]): CInt = extern

/**
 * `/proc/self/mountinfo` through [[SysFile]], then
 * `statvfs(3)` per filtered local mount (design §2 S7/S8). Polls every
 * 30 s (its own cadence, decoupled from [[strut.Main.TickMs]], same
 * "called every tick, gated internally" shape as [[MemReader]]) and on
 * `SIGUSR2` (`force = true`, called from the signal-pipe handler — the
 * one family whose AC names the signal explicitly). A `statvfs` errno
 * omits that mount, never faults the loop (R1).
 *
 * Choice (deviates from the AC's literal "through Scala Native posixlib"):
 * `scala.scalanative.posix.sys.statvfs` is bound to posixlib 0.5.12's own
 * `scalanative_statvfs_copy`, which never copies `f_blocks`/`f_bfree` —
 * every reading degraded to `None` (confirmed: the laptop and the desktop both have a
 * real `ext4` root, but every probed mount still read `blocks == 0`
 * through that binding). `strut_statvfs.c`, compiled against this
 * platform's own libc headers, is the fix that stays inside this repo —
 * the external library itself is never touched (loop rule: never fix the
 * library; this doesn't, it just stops calling into the broken shim).
 */
final class DiskReader(tickMs: Int = DiskReader.DefaultTickMs):
  private var elapsedMs           = 0
  private var usages: List[Usage] = Nil
  private var first               = true

  def poll(force: Boolean = false): List[Usage] =
    if first || force then
      first = false
      elapsedMs = 0
      usages = readUsages()
    else
      elapsedMs += tickMs
      if elapsedMs >= DiskReader.PollMs then
        elapsedMs = 0
        usages = readUsages()
    usages

  private def readUsages(): List[Usage] =
    SysFile.read("/proc/self/mountinfo") match
      case None       => Nil
      case Some(text) => MountFilter.local(MountInfo.parse(text)).flatMap(statvfsUsage)

  private def statvfsUsage(m: Mount): Option[Usage] =
    Zone:
      val out = stackalloc[CUnsignedLong](4)
      if DiskFfi.strut_statvfs(toCString(m.point), out) != 0 then None
      else DiskUsage.fromStatvfs(m.point, out(0).toLong, out(1).toLong, out(2).toLong, out(3).toLong)

object DiskReader:
  private val DefaultTickMs = 1000
  private val PollMs        = 30000
