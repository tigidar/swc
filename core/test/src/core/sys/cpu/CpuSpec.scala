package core.sys.cpu

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class CpuSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note: the loop host is a desktop, not the laptop — the
  // ticket's laptop capture is substituted with a desktop capture, recorded
  // here instead. The desktop: kernel 7.2.8, 32 logical CPUs, captured
  // 2026-10-21 with `cat /proc/stat` / `cat /proc/loadavg`. The real `intr`
  // line is ~380 fields; abbreviated below since CpuStat.parse never splits
  // it (matched by prefix only) — its length does not affect what is tested.

  private val StatText: String =
    """cpu  70736718 11174 15322813 6419056630 651187 3254528 1203359 0 444308 0
      |cpu0 2031929 208 454340 199869553 25709 172475 431623 0 10866 0
      |cpu1 2737306 231 483561 199951163 19862 74732 88322 0 5305 0
      |cpu2 3229575 768 1238604 198731573 36107 213559 56355 0 66370 0
      |intr 8615113611 0 6 0 0 0 0 0 0 0 92316 0 0 1088 0 0 0 0 801 163
      |ctxt 14065361649
      |btime 1790511092
      |processes 6501310
      |procs_running 2
      |procs_blocked 0
      |softirq 1497890533 570 192402553 4524 78054087 37824 0 595809 922763686 85949 303945531""".stripMargin

  private val LoadAvgText: String = "8.98 5.85 5.37 2/997 2307505"

  // ── CpuStat.parse ───────────────────────────────────────────────────

  test("parse: aggregate cpu line and three cpuN lines"):
    val Some(s) = CpuStat.parse(StatText): @unchecked
    assertEquals(s.total, CpuTimes(70736718, 11174, 15322813, 6419056630L, 651187, 3254528, 1203359, 0))
    assertEquals(s.cores.keySet, Set(0, 1, 2))
    assertEquals(s.cores(0), CpuTimes(2031929, 208, 454340, 199869553L, 25709, 172475, 431623, 0))

  test("parse: procs_running/procs_blocked/processes/ctxt/btime"):
    val Some(s) = CpuStat.parse(StatText): @unchecked
    assertEquals(s.procsRunning, Some(2))
    assertEquals(s.procsBlocked, Some(0))
    assertEquals(s.forks, Some(6501310L))
    assertEquals(s.ctxt, Some(14065361649L))
    assertEquals(s.btime, Some(1790511092L))

  test("parse: guest/guest_nice columns (10-column kernel) are read and not added into user/nice"):
    val Some(s) = CpuStat.parse(StatText): @unchecked
    // The aggregate line has guest=444308, guest_nice=0 as its 9th/10th fields;
    // CpuTimes.user must stay the raw 3rd-field value, not user + guest.
    assertEquals(s.total.user, 70736718L)

  test("parse: no aggregate cpu line is None"):
    assertEquals(CpuStat.parse("cpu0 1 2 3 4\nprocs_running 1\n"), None)

  test("parse: a cpuN line with fewer than 4 numeric fields is dropped"):
    val text = "cpu  1 2 3 4\ncpu0 1 2 3 4\ncpu1 1 2\n"
    val Some(s) = CpuStat.parse(text): @unchecked
    assertEquals(s.cores.keySet, Set(0))

  test("parse: 7- and 8-column cpu lines accepted, missing trailing fields default to 0"):
    val text7 = "cpu  1 2 3 4 5 6 7\n"
    val Some(s7) = CpuStat.parse(text7): @unchecked
    assertEquals(s7.total, CpuTimes(1, 2, 3, 4, 5, 6, 7, 0))
    val text8 = "cpu  1 2 3 4 5 6 7 8\n"
    val Some(s8) = CpuStat.parse(text8): @unchecked
    assertEquals(s8.total, CpuTimes(1, 2, 3, 4, 5, 6, 7, 8))

  test("parse: intr/softirq lines never cause a failure however many fields they carry"):
    val text = "cpu  1 2 3 4\nintr 1 2 3 x y z not-a-number\nsoftirq also not numbers at all\n"
    assert(CpuStat.parse(text).isDefined)

  property("parse is total on arbitrary strings"):
    forAll: (s: String) =>
      CpuStat.parse(s)
      true

  // ── LoadAvg.parse ───────────────────────────────────────────────────

  test("parse: 8.98 5.85 5.37 2/997 2307505"):
    assertEquals(LoadAvg.parse(LoadAvgText), Some(LoadAvg(8.98, 5.85, 5.37, 2, 997, 2307505)))

  test("parse: malformed text is None"):
    assertEquals(LoadAvg.parse("not a loadavg line"), None)
    assertEquals(LoadAvg.parse(""), None)
    assertEquals(LoadAvg.parse("1.0 1.0 1.0 nope 1"), None)

  property("LoadAvg.parse is total on arbitrary strings"):
    forAll: (s: String) =>
      LoadAvg.parse(s)
      true

  // ── CpuUsage.between ────────────────────────────────────────────────

  test("between(s, s): totalPct is None (Δtotal = 0)"):
    val Some(s) = CpuStat.parse(StatText): @unchecked
    assertEquals(CpuUsage.between(s, s).totalPct, None)

  test("between: a core present in only one sample is omitted"):
    val a = StatSample(CpuTimes(0, 0, 0, 0, 0, 0, 0, 0), Map(0 -> CpuTimes(0, 0, 0, 0, 0, 0, 0, 0), 1 -> CpuTimes(0, 0, 0, 0, 0, 0, 0, 0)), None, None, None, None, None)
    val b = StatSample(CpuTimes(100, 0, 0, 0, 0, 0, 0, 0), Map(0 -> CpuTimes(100, 0, 0, 0, 0, 0, 0, 0)), None, None, None, None, None)
    val u = CpuUsage.between(a, b)
    assertEquals(u.perCore.map(_._1), List(0))

  test("between: a straightforward busy delta"):
    val a = StatSample(CpuTimes(0, 0, 0, 0, 0, 0, 0, 0), Map.empty, None, None, None, None, None)
    val b = StatSample(CpuTimes(50, 0, 0, 50, 0, 0, 0, 0), Map.empty, None, None, None, None, None)
    assertEquals(CpuUsage.between(a, b).totalPct, Some(50.0))

  private def genTimes: Gen[CpuTimes] =
    for
      u  <- Gen.choose(0L, 100000L)
      n  <- Gen.choose(0L, 100000L)
      s  <- Gen.choose(0L, 100000L)
      i  <- Gen.choose(0L, 100000L)
      io <- Gen.choose(0L, 100000L)
      ir <- Gen.choose(0L, 100000L)
      so <- Gen.choose(0L, 100000L)
      st <- Gen.choose(0L, 100000L)
    yield CpuTimes(u, n, s, i, io, ir, so, st)

  private def addDelta(t: CpuTimes, d: CpuTimes): CpuTimes =
    CpuTimes(
      t.user + d.user, t.nice + d.nice, t.system + d.system, t.idle + d.idle,
      t.iowait + d.iowait, t.irq + d.irq, t.softirq + d.softirq, t.steal + d.steal)

  private val CoreIds = List(0, 1, 2)

  private def genMonotonePair: Gen[(StatSample, StatSample)] =
    for
      baseTotal  <- genTimes
      deltaTotal <- genTimes
      baseCores  <- Gen.listOfN(CoreIds.length, genTimes)
      deltaCores <- Gen.listOfN(CoreIds.length, genTimes)
    yield
      val aCores = CoreIds.zip(baseCores).toMap
      val bCores = CoreIds.zip(baseCores.zip(deltaCores).map((b, d) => addDelta(b, d))).toMap
      val a = StatSample(baseTotal, aCores, None, None, None, None, None)
      val b = StatSample(addDelta(baseTotal, deltaTotal), bCores, None, None, None, None, None)
      (a, b)

  property("between on monotone sample pairs: every percentage is in 0..100"):
    forAll(genMonotonePair): (a, b) =>
      val u = CpuUsage.between(a, b)
      u.totalPct.forall(p => p >= 0.0 && p <= 100.0) &&
        u.perCore.forall((_, p) => p >= 0.0 && p <= 100.0)

  property("between: a core removed in b is absent from perCore"):
    forAll(genMonotonePair): (a, b0) =>
      val b = b0.copy(cores = b0.cores - 2)
      !CpuUsage.between(a, b).perCore.exists(_._1 == 2)

  // ── CpuFormat ───────────────────────────────────────────────────────

  test("compact: cpu NN% integer, half-up"):
    assertEquals(CpuFormat.compact(Some(CpuUsage(Some(12.4), Nil))), "cpu 12%")
    assertEquals(CpuFormat.compact(Some(CpuUsage(Some(12.5), Nil))), "cpu 13%")

  test("compact: cpu -- when None or totalPct is None"):
    assertEquals(CpuFormat.compact(None), "cpu --")
    assertEquals(CpuFormat.compact(Some(CpuUsage(None, Nil))), "cpu --")

  test("detailLines: load, tasks, forks/s, then per-core lines sorted by index"):
    val l = LoadAvg(1.24, 1.16, 1.15, 1, 428, 18494)
    val s = StatSample(CpuTimes(0, 0, 0, 0, 0, 0, 0, 0), Map.empty, Some(1), Some(0), None, None, None)
    val u = CpuUsage(Some(12.0), List(1 -> 10.0, 0 -> 4.0))
    assertEquals(
      CpuFormat.detailLines(Some(u), Some(l), Some(s), Some(3.0)),
      List("load 1.24 1.16 1.15", "tasks 428 (1 running, 0 blocked)", "forks/s 3", "cpu0  4%", "cpu1  10%"))

  test("detailLines: absent inputs drop their lines"):
    assertEquals(CpuFormat.detailLines(None, None, None, None), Nil)

  property("compact is at most 8 code points"):
    forAll(Gen.option(Gen.choose(0.0, 100.0))): pctOpt =>
      val text = CpuFormat.compact(pctOpt.map(p => CpuUsage(Some(p), Nil)))
      text.codePointCount(0, text.length) <= 8
