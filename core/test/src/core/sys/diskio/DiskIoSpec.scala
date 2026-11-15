package core.sys.diskio

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class DiskIoSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a desktop, not the laptop — this fixture is synthetic,
  // reproducing the laptop-shaped layout the design doc's S9 row implies
  // (nvme0n1, two partitions, dm-0, loop0..7), captured as of 2026-10-20,
  // 5.5+'s 20-column row shape (discards + flush).

  private val Yoga2DiskStats: String =
    """ 259       0 nvme0n1 123456  789 2345678 12345 234567  456 3456789 23456 0 34567 45678 100 0 2000 50 10 5
      | 259       1 nvme0n1p1   500   10   10000    50    20    2    1000    10 0    60    70   0 0    0  0  0 0
      | 259       2 nvme0n1p2  2000   20   40000   150   300    5    6000    40 0   200   250   0 0    0  0  0 0
      | 253       0 dm-0     100000    0 2000000 10000 150000    0 2500000 15000 0 20000 25000   0 0    0  0  0 0
      |   7       0 loop0        10    0      80     5     0    0       0     0 0     5     5   0 0    0  0  0 0
      |   7       1 loop1         0    0       0     0     0    0       0     0 0     0     0   0 0    0  0  0 0
      |""".stripMargin

  // Pre-4.18 (14-column) capture: no discard, no flush fields.
  private val LegacyDiskStats: String =
    """   8       0 sda 50000  100 1000000  5000 60000  200 1500000  8000 0 10000 15000
      |""".stripMargin

  // ── DiskStats.parse ─────────────────────────────────────────────────

  test("parse: laptop fixture's 6 rows, name/reads/sectorsRead/writes/sectorsWritten/ioMs read by position"):
    val cs = DiskStats.parse(Yoga2DiskStats)
    assertEquals(cs.length, 6)
    val nvme = cs.find(_.name == "nvme0n1").get
    assertEquals(nvme.readsDone, 123456L)
    assertEquals(nvme.sectorsRead, 2345678L)
    assertEquals(nvme.writesDone, 234567L)
    assertEquals(nvme.sectorsWritten, 3456789L)
    assertEquals(nvme.ioMs, 34567L)

  test("parse: 20-column rows (5.5+, discard + flush) still parse by position"):
    val cs = DiskStats.parse(Yoga2DiskStats)
    assertEquals(cs.map(_.name).toSet, Set("nvme0n1", "nvme0n1p1", "nvme0n1p2", "dm-0", "loop0", "loop1"))

  test("parse: pre-4.18 14-column row parses the same positional fields"):
    val cs = DiskStats.parse(LegacyDiskStats)
    assertEquals(cs, List(DiskCounters("sda", 50000L, 1000000L, 60000L, 1500000L, 10000L)))

  test("parse: a row shorter than 14 columns is dropped"):
    val tooShort = "8 0 sda 1 2 3 4 5 6 7 8 9\n"
    assertEquals(DiskStats.parse(tooShort), Nil)

  test("parse: a blank line is dropped, not thrown on"):
    assertEquals(DiskStats.parse("\n\n"), Nil)

  property("parse is total on arbitrary text"):
    forAll(Gen.asciiPrintableStr): text =>
      DiskStats.parse(text)
      true

  // ── DiskFilter.physical ─────────────────────────────────────────────

  private val Physical = Set("nvme0n1")

  test("physical: laptop fixture keeps only nvme0n1, drops its partitions, dm-0 and loop devices"):
    val kept = DiskFilter.physical(DiskStats.parse(Yoga2DiskStats), Physical.contains)
    assertEquals(kept.map(_.name), List("nvme0n1"))

  property("physical never keeps a name hasDeviceLink rejects"):
    forAll(Gen.listOf(genCounters), Gen.listOf(Gen.oneOf("nvme0n1", "dm-0", "loop0"))): (cs, allowed) =>
      val kept = DiskFilter.physical(cs, allowed.toSet.contains)
      kept.forall(c => allowed.contains(c.name))

  // ── DiskRate.between ────────────────────────────────────────────────

  private def counters(name: String, reads: Long, secR: Long, writes: Long, secW: Long, ioMs: Long) =
    DiskCounters(name, reads, secR, writes, secW, ioMs)

  test("between: a typical 2 s delta"):
    val a = List(counters("nvme0n1", 100L, 1000L, 50L, 2000L, 300L))
    val b = List(counters("nvme0n1", 110L, 3000L, 55L, 2800L, 500L))
    val List(r) = DiskRate.between(a, b, 2000L): @unchecked
    assertEquals(r.name, "nvme0n1")
    assertEquals(r.readBps, 2000L * 512 / 2.0)
    assertEquals(r.writeBps, 800L * 512 / 2.0)
    assertEquals(r.busyPct, 10.0)

  test("between: any counter decrease omits that disk"):
    val a = List(counters("nvme0n1", 100L, 1000L, 50L, 2000L, 300L))
    val b = List(counters("nvme0n1", 110L, 999L, 55L, 2800L, 500L)) // sectorsRead decreased
    assertEquals(DiskRate.between(a, b, 2000L), Nil)

  test("between: a name in only one sample is omitted"):
    val a = List(counters("nvme0n1", 100L, 1000L, 50L, 2000L, 300L))
    val b = List(counters("dm-0", 10L, 10L, 10L, 10L, 10L))
    assertEquals(DiskRate.between(a, b, 2000L), Nil)

  test("between: dtMs <= 0 -> Nil"):
    val a = List(counters("nvme0n1", 100L, 1000L, 50L, 2000L, 300L))
    val b = List(counters("nvme0n1", 110L, 3000L, 55L, 2800L, 500L))
    assertEquals(DiskRate.between(a, b, 0L), Nil)
    assertEquals(DiskRate.between(a, b, -1L), Nil)

  property("rates are never negative and busyPct is always in 0..100"):
    forAll(Gen.listOf(genCounters), Gen.choose(1L, 60000L)): (cs, dtMs) =>
      val rs = DiskRate.between(cs, cs.map(bump), dtMs)
      rs.forall(r => r.readBps >= 0 && r.writeBps >= 0 && r.busyPct >= 0 && r.busyPct <= 100)

  property("a decreasing counter never yields a rate for that disk"):
    forAll(genCounters, Gen.choose(1, 5)): (a, field) =>
      val b = field match
        case 1 => a.copy(readsDone = math.max(0L, a.readsDone - 1))
        case 2 => a.copy(sectorsRead = math.max(0L, a.sectorsRead - 1))
        case 3 => a.copy(writesDone = math.max(0L, a.writesDone - 1))
        case 4 => a.copy(sectorsWritten = math.max(0L, a.sectorsWritten - 1))
        case _ => a.copy(ioMs = math.max(0L, a.ioMs - 1))
      // a field already at 0 cannot decrease further — b equals a, no delta to assert on.
      b == a || DiskRate.between(List(a), List(b), 1000L).isEmpty

  // ── DiskIoFormat ────────────────────────────────────────────────────

  test("compact: summed read/write over disks, binary units"):
    val rs = List(Rate("nvme0n1", 1_258_291.0, 307_200.0, 4.0), Rate("sda", 0.0, 0.0, 0.0))
    assertEquals(DiskIoFormat.compact(rs), "io r 1.2M w 300K")

  test("compact: no rates -> io --"):
    assertEquals(DiskIoFormat.compact(Nil), "io --")

  test("detailLines: sorted by name, rate pair and busy percent"):
    val rs = List(Rate("sda", 0.0, 0.0, 0.0), Rate("nvme0n1", 1_258_291.0, 307_200.0, 4.0))
    assertEquals(
      DiskIoFormat.detailLines(rs),
      List("nvme0n1  r 1.2M/s  w 300K/s  busy 4%", "sda  r 0/s  w 0/s  busy 0%")
    )

  test("fields: read/write summed, busy the busiest disk"):
    val rs = List(Rate("nvme0n1", 1_258_291.0, 307_200.0, 4.0), Rate("sda", 0.0, 0.0, 90.0))
    assertEquals(DiskIoFormat.fields(rs), Map("read" -> "1.2M", "write" -> "300K", "busy" -> "90"))

  test("fields: no rates -> all zero"):
    assertEquals(DiskIoFormat.fields(Nil), Map("read" -> "0", "write" -> "0", "busy" -> "0"))

  property("compact and detailLines are total on arbitrary rate lists"):
    forAll(Gen.listOf(genRate)): rs =>
      DiskIoFormat.compact(rs)
      DiskIoFormat.detailLines(rs)
      DiskIoFormat.fields(rs)
      true

  // ── Generators ──────────────────────────────────────────────────────

  private def bump(c: DiskCounters): DiskCounters =
    c.copy(
      readsDone = c.readsDone + 1,
      sectorsRead = c.sectorsRead + 100,
      writesDone = c.writesDone + 1,
      sectorsWritten = c.sectorsWritten + 100,
      ioMs = c.ioMs + 10
    )

  private def genCounters: Gen[DiskCounters] =
    for
      name   <- Gen.oneOf("nvme0n1", "sda", "dm-0")
      reads  <- Gen.choose(0L, 1_000_000L)
      secR   <- Gen.choose(0L, 1_000_000_000L)
      writes <- Gen.choose(0L, 1_000_000L)
      secW   <- Gen.choose(0L, 1_000_000_000L)
      ioMs   <- Gen.choose(0L, 1_000_000L)
    yield DiskCounters(name, reads, secR, writes, secW, ioMs)

  private def genRate: Gen[Rate] =
    for
      name  <- Gen.oneOf("nvme0n1", "sda")
      read  <- Gen.choose(0.0, 1_000_000_000.0)
      write <- Gen.choose(0.0, 1_000_000_000.0)
      busy  <- Gen.choose(0.0, 100.0)
    yield Rate(name, read, write, busy)
