package core.sys.disk

/** One filtered mount's `statvfs(3)` reading, in bytes. */
final case class Usage(point: String, sizeBytes: Long, usedBytes: Long, availBytes: Long)

/**
 * The `statvfs(3)` struct turned into a
 * [[Usage]]. Pure and total — the shell (`strut.sys.DiskReader`) owns the
 * syscall and its errno.
 */
object DiskUsage:

  /**
   * `blocks == 0` (a degenerate statvfs, e.g. a pseudo filesystem that
   * slipped through the type filter) or `frsize == 0` (division by zero)
   * omits the mount. `used = (blocks − bfree)·frsize` counts blocks
   * reserved for root as used, same as `df`; `avail = bavail·frsize` is
   * what an unprivileged process can still write.
   */
  def fromStatvfs(point: String, blocks: Long, bfree: Long, bavail: Long, frsize: Long): Option[Usage] =
    if blocks == 0 || frsize == 0 then None
    else Some(Usage(point, blocks * frsize, (blocks - bfree) * frsize, bavail * frsize))

  /** `used / (used + avail)`, the `df` convention, rounded up; `0` when both are `0` (no division by zero). */
  def pct(u: Usage): Int =
    val denom = u.usedBytes + u.availBytes
    if denom <= 0 then 0
    else math.ceil(u.usedBytes * 100.0 / denom).toInt
