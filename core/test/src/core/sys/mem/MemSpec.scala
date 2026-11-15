package core.sys.mem

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class MemSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a 65 GB desktop, not the 15.8 GB laptop — the
  // meminfo fixture below is synthetic, reproducing the laptop-shaped values
  // the design doc's detail-line example implies (§2 S5/S6: total 15.1G,
  // available 13.2G, used 2.0G/13%, buffers+cache 10.6G, shmem 183M, dirty
  // 1.7M, no swap, zswap unused), captured as of 2026-10-20. `/proc/swaps`
  // below, in contrast, is a genuine desktop capture (`cat /proc/swaps`,
  // 2026-10-21) — the desktop also has no swap configured, matching the laptop.

  private val Yoga2MemInfo: String =
    """MemTotal:       15884877 kB
      |MemFree:         1500000 kB
      |MemAvailable:   13789822 kB
      |Buffers:          200000 kB
      |Cached:         10000000 kB
      |SwapCached:            0 kB
      |SReclaimable:     914905 kB
      |SwapTotal:             0 kB
      |SwapFree:              0 kB
      |Zswap:                 0 kB
      |Zswapped:              0 kB
      |Dirty:              1740 kB
      |Writeback:             0 kB
      |Shmem:            187801 kB
      |HugePages_Total:       0
      |""".stripMargin

  private val HeaderOnlySwaps: String =
    "Filename\t\t\t\tType\t\tSize\t\tUsed\t\tPriority\n"

  private val HandWrittenSwaps: String =
    """Filename                                Type            Size            Used            Priority
      |/dev/zram0                              partition       8388608         314573          100
      |/mnt/swap\040file                       file            2097152         0               -2
      |not a well-formed row at all""".stripMargin

  // ── MemInfo.parse ───────────────────────────────────────────────────

  test("parse: laptop fixture's keys and kB values"):
    val m = MemInfo.parse(Yoga2MemInfo)
    assertEquals(m("MemTotal"), 15884877L)
    assertEquals(m("MemAvailable"), 13789822L)
    assertEquals(m("Dirty"), 1740L)

  test("parse: a HugePages_* line's plain integer (no kB suffix) still parses"):
    assertEquals(MemInfo.parse(Yoga2MemInfo)("HugePages_Total"), 0L)

  test("parse: a line without a colon, or without a leading integer, is dropped"):
    val text = "not a meminfo line\nMemTotal: 1000 kB\nGarbage: nope\n"
    assertEquals(MemInfo.parse(text), Map("MemTotal" -> 1000L))

  property("parse is total on arbitrary text"):
    forAll(Gen.asciiPrintableStr): text =>
      MemInfo.parse(text)
      true

  // ── MemInfo.summary ─────────────────────────────────────────────────

  test("summary: laptop fixture, MemAvailable preferred, not estimated"):
    val Some(s) = MemInfo.summary(MemInfo.parse(Yoga2MemInfo)): @unchecked
    assertEquals(s.totalKb, 15884877L)
    assertEquals(s.availableKb, 13789822L)
    assertEquals(s.estimated, false)
    assertEquals(s.buffersCacheKb, Some(200000L + 10000000L + 914905L))
    assertEquals(s.shmemKb, Some(187801L))
    assertEquals(s.dirtyKb, Some(1740L))
    assertEquals(s.writebackKb, Some(0L))
    assertEquals(s.swapTotalKb, 0L)
    assertEquals(s.zswapKb, Some(0L))
    assertEquals(s.zswappedKb, Some(0L))

  test("summary: no MemTotal -> None"):
    assertEquals(MemInfo.summary(Map("MemFree" -> 1000L)), None)

  test("summary: MemAvailable absent (kernel < 3.14) falls back to MemFree + Buffers + Cached, estimated"):
    val m = Map("MemTotal" -> 1000000L, "MemFree" -> 200000L, "Buffers" -> 50000L, "Cached" -> 100000L)
    val Some(s) = MemInfo.summary(m): @unchecked
    assertEquals(s.availableKb, 350000L)
    assertEquals(s.estimated, true)

  test("summary: buffersCacheKb is None unless Buffers, Cached and SReclaimable all exist"):
    val m = Map("MemTotal" -> 1000L, "Buffers" -> 1L, "Cached" -> 1L)
    assertEquals(MemInfo.summary(m).flatMap(_.buffersCacheKb), None)

  property("summary's estimated flag is set iff MemAvailable is absent"):
    forAll(genMemInfoMap): m =>
      MemInfo.summary(m).forall(s => s.estimated == !m.contains("MemAvailable"))

  // ── Swaps.parse ─────────────────────────────────────────────────────

  test("parse: header-only file (laptop / desktop: no swap) -> Nil"):
    assertEquals(Swaps.parse(HeaderOnlySwaps), Nil)

  test("parse: hand-written fixture, \\040-escaped path unescaped, malformed row dropped"):
    assertEquals(
      Swaps.parse(HandWrittenSwaps),
      List(
        SwapDev("/dev/zram0", "partition", 8388608L, 314573L, 100),
        SwapDev("/mnt/swap file", "file", 2097152L, 0L, -2)
      )
    )

  property("parse is total on arbitrary text"):
    forAll(Gen.asciiPrintableStr): text =>
      Swaps.parse(text)
      true

  // ── MemFormat.compactSuffix ─────────────────────────────────────────

  test("compactSuffix: no swap -> empty"):
    val Some(s) = MemInfo.summary(MemInfo.parse(Yoga2MemInfo)): @unchecked
    assertEquals(MemFormat.compactSuffix(s), "")

  test("compactSuffix: swap present, trailing .0 trimmed"):
    val s = yoga2Summary.copy(swapTotalKb = 8388608L, swapFreeKb = 8074035L) // used 314573 kB ~= 0.3G
    assertEquals(MemFormat.compactSuffix(s), " swap 0.3/8G")

  property("compactSuffix is empty iff swapTotalKb == 0"):
    forAll(genSummary): s =>
      (MemFormat.compactSuffix(s) == "") == (s.swapTotalKb == 0L)

  // ── MemFormat.detailLines ───────────────────────────────────────────

  test("detailLines: laptop fixture's used/available/buffers+cache/shmem/dirty+writeback/zswap, no swap device lines"):
    val Some(s) = MemInfo.summary(MemInfo.parse(Yoga2MemInfo)): @unchecked
    assertEquals(
      MemFormat.detailLines(s, Nil),
      List(
        "used 2.0G of 15.1G (13%)",
        "available 13.2G",
        "buffers/cache 10.6G",
        "shmem 183M",
        "dirty 1.7M  writeback 0",
        "zswap 0 (0 stored)"
      )
    )

  test("detailLines: one line per swap device, appended after the meminfo lines"):
    val s = yoga2Summary.copy(swapTotalKb = 8388608L, swapFreeKb = 8074035L)
    val dev = SwapDev("/dev/zram0", "zram", 8388608L, 314573L, 100)
    assert(MemFormat.detailLines(s, List(dev)).last == "/dev/zram0 zram 0.3G/8.0G prio 100")

  test("detailLines: a field nobody defines drops that line"):
    val bare = MemSummary(1000L, 400L, false, None, None, None, None, 0L, 0L, None, None)
    assertEquals(MemFormat.detailLines(bare, Nil), List("used 600K of 1000K (60%)", "available 400K"))

  // ── MemFormat.fields ────────────────────────────────────────────────

  test("fields: used, total, pct, swap_used, swap_total"):
    val Some(s) = MemInfo.summary(MemInfo.parse(Yoga2MemInfo)): @unchecked
    assertEquals(
      MemFormat.fields(s),
      Map("used" -> "2.0G", "total" -> "15.1G", "pct" -> "13", "swap_used" -> "0", "swap_total" -> "0")
    )

  // ── Properties ──────────────────────────────────────────────────────

  property("used is never greater than total (availableKb is never negative)"):
    forAll(genSummary): s =>
      (s.totalKb - s.availableKb) <= s.totalKb

  property("detailLines and compactSuffix are total on arbitrary summaries"):
    forAll(genSummary, Gen.listOf(genSwapDev)): (s, swaps) =>
      MemFormat.detailLines(s, swaps)
      MemFormat.compactSuffix(s)
      true

  // ── Generators ──────────────────────────────────────────────────────

  private def yoga2Summary: MemSummary = MemInfo.summary(MemInfo.parse(Yoga2MemInfo)).get

  private def genMemInfoMap: Gen[Map[String, Long]] =
    val genVal = Gen.option(Gen.choose(0L, 100000000L))
    for
      total <- Gen.option(Gen.choose(1L, 100000000L))
      free  <- genVal; avail <- genVal; buf <- genVal; cached <- genVal; sre <- genVal
    yield List(
      "MemTotal" -> total, "MemFree" -> free, "MemAvailable" -> avail,
      "Buffers" -> buf, "Cached" -> cached, "SReclaimable" -> sre
    ).collect { case (k, Some(v)) => k -> v }.toMap

  private def genSummary: Gen[MemSummary] =
    for
      total    <- Gen.choose(0L, 100000000L)
      avail    <- Gen.choose(0L, 100000000L)
      swapTot  <- Gen.choose(0L, 20000000L)
      swapFree <- Gen.choose(0L, 20000000L)
    yield MemSummary(total, avail, false, Some(1L), Some(1L), Some(1L), Some(1L), swapTot, swapFree, Some(0L), Some(0L))

  private def genSwapDev: Gen[SwapDev] =
    for
      size <- Gen.choose(0L, 20000000L)
      used <- Gen.choose(0L, 20000000L)
      prio <- Gen.choose(-2, 200)
    yield SwapDev("/dev/zram0", "partition", size, used, prio)
