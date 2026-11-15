package core.sys.diskio

/**
 * Physical disks only.
 * `hasDeviceLink` is the shell's answer to "does `/sys/block/<name>/device`
 * exist" — a partition is never a key in `/sys/block` at all, and
 * `dm-*`/`loop*`/`md*`/`zram*` are virtual block devices with no `device`
 * link, so this one predicate is the whole exclusion (laptop: `nvme0n1`
 * kept; `dm-0`, `loop0..7` dropped).
 */
object DiskFilter:

  def physical(cs: List[DiskCounters], hasDeviceLink: String => Boolean): List[DiskCounters] =
    cs.filter(c => hasDeviceLink(c.name))
