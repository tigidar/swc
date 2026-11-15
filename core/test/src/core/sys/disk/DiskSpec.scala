package core.sys.disk

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class DiskSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs):
  // the loop host is a desktop, not the laptop — this fixture is synthetic,
  // reproducing the laptop-shaped layout the design doc's S7 row implies
  // (§2 S7: `/` and `/nix/store` share `/dev/mapper/nixos`), captured as
  // of 2026-10-20.

  private val Yoga2MountInfo: String =
    """25 1 254:0 / / rw,relatime shared:1 - ext4 /dev/mapper/nixos rw,errors=remount-ro
      |26 25 254:0 / /nix/store rw,relatime shared:1 - ext4 /dev/mapper/nixos rw,errors=remount-ro
      |27 1 259:1 / /boot rw,relatime - vfat /dev/nvme0n1p1 rw,fmask=0022,dmask=0022
      |28 1 0:3 / /proc rw,nosuid,nodev,noexec,relatime - proc proc rw
      |29 1 0:20 / /sys rw,nosuid,nodev,noexec,relatime - sysfs sysfs rw
      |30 1 0:25 / /dev rw,nosuid - devtmpfs devtmpfs rw,size=4096k
      |31 1 0:40 / /run/user/1000/doc rw,nosuid,nodev,relatime - fuse.portal portal rw,user_id=1000
      |32 1 0:41 / /mnt/nfs rw,relatime - nfs4 server:/export rw,vers=4.2
      |""".stripMargin

  private val EscapedAndNfsFixture: String =
    """33 1 253:5 / /mnt/My\040Drive rw,relatime - ext4 /dev/sdb1 rw
      |34 1 0:42 / /mnt/nfs2 rw,relatime - nfs4 server2:/export rw
      |not a well-formed mountinfo line at all
      |""".stripMargin

  // ── MountInfo.parse ─────────────────────────────────────────────────

  test("parse: laptop fixture's 8 well-formed rows, fsType/majMin/point read correctly"):
    val ms = MountInfo.parse(Yoga2MountInfo)
    assertEquals(ms.length, 8)
    val root = ms.find(_.id == 25).get
    assertEquals(root.point, "/")
    assertEquals(root.fsType, "ext4")
    assertEquals(root.majMin, (254, 0))
    assertEquals(root.source, "/dev/mapper/nixos")
    val nixStore = ms.find(_.id == 26).get
    assertEquals(nixStore.point, "/nix/store")
    assertEquals(nixStore.majMin, (254, 0))

  test("parse: optional fields (e.g. shared:1) before the separator are skipped, not mistaken for fsType"):
    val Some(root) = MountInfo.parse(Yoga2MountInfo).find(_.id == 25): @unchecked
    assertEquals(root.options, List("rw", "relatime"))
    assertEquals(root.fsType, "ext4")

  test("parse: \\040-escaped mount point unescaped, malformed row dropped"):
    val ms = MountInfo.parse(EscapedAndNfsFixture)
    assertEquals(ms.length, 2)
    assertEquals(ms.find(_.id == 33).map(_.point), Some("/mnt/My Drive"))
    assertEquals(ms.find(_.id == 34).map(_.fsType), Some("nfs4"))

  property("parse is total on arbitrary text"):
    forAll(Gen.asciiPrintableStr): text =>
      MountInfo.parse(text)
      true

  // ── MountFilter.local ───────────────────────────────────────────────

  test("local: laptop fixture keeps only the ext4 root (shortest point) and the vfat /boot, drops pseudo/fuse/nfs"):
    val kept = MountFilter.local(MountInfo.parse(Yoga2MountInfo)).sortBy(_.point)
    assertEquals(kept.map(_.point), List("/", "/boot"))
    assertEquals(kept.map(_.fsType), List("ext4", "vfat"))

  test("local: an nfs4 mount never survives even when it is the only candidate"):
    assertEquals(MountFilter.local(MountInfo.parse(EscapedAndNfsFixture)).map(_.fsType), List("ext4"))

  private val NetworkOrFuseTypes = Set("nfs", "nfs3", "nfs4", "cifs", "smb3", "fuse", "9p")

  property("local never returns a network or FUSE type and never two mounts with one majMin"):
    forAll(Gen.listOf(genMount)): ms =>
      val kept = MountFilter.local(ms)
      kept.forall(m => !NetworkOrFuseTypes.contains(m.fsType) && !m.fsType.startsWith("fuse.")) &&
        kept.map(_.majMin).distinct.length == kept.length

  // ── DiskUsage.fromStatvfs / pct ─────────────────────────────────────

  test("fromStatvfs: a typical reading"):
    val Some(u) = DiskUsage.fromStatvfs("/", blocks = 1000L, bfree = 400L, bavail = 350L, frsize = 4096L): @unchecked
    assertEquals(u.sizeBytes, 1000L * 4096L)
    assertEquals(u.usedBytes, 600L * 4096L)
    assertEquals(u.availBytes, 350L * 4096L)

  test("fromStatvfs: blocks == 0 -> None"):
    assertEquals(DiskUsage.fromStatvfs("/", 0L, 0L, 0L, 4096L), None)

  test("fromStatvfs: frsize == 0 -> None"):
    assertEquals(DiskUsage.fromStatvfs("/", 1000L, 400L, 350L, 0L), None)

  test("pct: df convention, rounded up"):
    // used 600, avail 350 -> 600 / 950 = 63.16% -> 64
    val Some(u) = DiskUsage.fromStatvfs("/", 1000L, 400L, 350L, 1L): @unchecked
    assertEquals(DiskUsage.pct(u), 64)

  property("pct is always in 0..100"):
    forAll(Gen.choose(0L, 1_000_000_000_000L), Gen.choose(0L, 1_000_000_000_000L)): (used, avail) =>
      val u = Usage("/", used + avail, used, avail)
      val p = DiskUsage.pct(u)
      p >= 0 && p <= 100

  // ── DiskFormat ──────────────────────────────────────────────────────

  test("compact: the / mount, percentage only"):
    val root  = Usage("/", 670L * 1024 * 1024 * 1024, 290L * 1024 * 1024 * 1024, 380L * 1024 * 1024 * 1024)
    val other = Usage("/boot", 100L * 1024 * 1024, 10L * 1024 * 1024, 90L * 1024 * 1024)
    assertEquals(DiskFormat.compact(List(other, root)), s"/ ${DiskUsage.pct(root)}%")

  test("compact: no / mount -> the largest by size"):
    val small = Usage("/boot", 100L * 1024 * 1024, 10L * 1024 * 1024, 90L * 1024 * 1024)
    val big   = Usage("/home", 500L * 1024 * 1024 * 1024, 100L * 1024 * 1024 * 1024, 400L * 1024 * 1024 * 1024)
    assertEquals(DiskFormat.compact(List(small, big)), s"/home ${DiskUsage.pct(big)}%")

  test("compact: no mounts at all -> disk --"):
    assertEquals(DiskFormat.compact(Nil), "disk --")

  test("detailLines: sorted by point, used/size and percentage"):
    val root = Usage("/", 670L * 1024 * 1024 * 1024, 290L * 1024 * 1024 * 1024, 380L * 1024 * 1024 * 1024)
    val boot = Usage("/boot", 100L * 1024 * 1024, 10L * 1024 * 1024, 90L * 1024 * 1024)
    assertEquals(
      DiskFormat.detailLines(List(root, boot)),
      List(
        s"/  290.0G/670.0G (${DiskUsage.pct(root)}%)",
        s"/boot  10M/100M (${DiskUsage.pct(boot)}%)"
      )
    )

  test("fields: the root mount's pct/used/size/avail"):
    val root = Usage("/", 670L * 1024 * 1024 * 1024, 290L * 1024 * 1024 * 1024, 380L * 1024 * 1024 * 1024)
    assertEquals(
      DiskFormat.fields(List(root)),
      Map("pct" -> DiskUsage.pct(root).toString, "used" -> "290.0G", "size" -> "670.0G", "avail" -> "380.0G")
    )

  test("fields: no mounts -> all zero"):
    assertEquals(DiskFormat.fields(Nil), Map("pct" -> "0", "used" -> "0", "size" -> "0", "avail" -> "0"))

  property("compact and detailLines are total on arbitrary usage lists"):
    forAll(Gen.listOf(genUsage)): us =>
      DiskFormat.compact(us)
      DiskFormat.detailLines(us)
      DiskFormat.fields(us)
      true

  // ── Generators ──────────────────────────────────────────────────────

  private def genMount: Gen[Mount] =
    for
      id     <- Gen.choose(1, 200)
      maj    <- Gen.choose(0, 300)
      min    <- Gen.choose(0, 300)
      point  <- Gen.oneOf("/", "/boot", "/home", "/mnt/x", "/nix/store")
      fsType <- Gen.oneOf(
        "ext4", "xfs", "btrfs", "vfat", "zfs", // local
        "nfs4", "cifs", "smb3", "fuse.sshfs", "9p", "squashfs", "iso9660", "proc", "sysfs" // excluded
      )
    yield Mount(id, (maj, min), "/", point, List("rw"), fsType, "/dev/x")

  private def genUsage: Gen[Usage] =
    for
      point <- Gen.oneOf("/", "/boot", "/home")
      size  <- Gen.choose(0L, 1_000_000_000_000L)
      used  <- Gen.choose(0L, size)
      avail <- Gen.choose(0L, size)
    yield Usage(point, size, used, avail)
