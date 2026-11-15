package core.sys.disk

/**
 * A type allow-list, not
 * 'device under /dev'. `statvfs` on a hung network filesystem can block
 * the single-threaded poll loop, so only local block-backed types are
 * kept — the allow-list itself is the exclusion: `nfs*`/`cifs`/`smb3`/
 * `fuse*`/`9p` (network and FUSE), `squashfs`, `iso9660` are never in it.
 */
object MountFilter:

  private val LocalTypes = Set(
    "ext2", "ext3", "ext4", "xfs", "btrfs", "f2fs", "vfat", "exfat",
    "ntfs3", "ntfs", "zfs", "bcachefs", "jfs", "reiserfs"
  )

  /**
   * Local block-backed mounts only, deduped by `major:minor` keeping the
   * shortest `point` (laptop: `/nix/store` shares `/dev/mapper/nixos` with
   * `/`). btrfs subvolumes and zfs datasets report distinct anonymous
   * `majMin` values per subvolume, so they are never merged by this rule.
   */
  def local(ms: List[Mount]): List[Mount] =
    ms.filter(m => LocalTypes.contains(m.fsType))
      .groupBy(_.majMin)
      .values
      .map(_.minBy(_.point.length))
      .toList
