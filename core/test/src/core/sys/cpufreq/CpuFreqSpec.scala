package core.sys.cpufreq

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class CpuFreqSpec extends ScalaCheckSuite:

  // ── Fixture ─────────────────────────────────────────────────────────
  // Host note (same as CpuSpec): the loop
  // host is a desktop, and cpufreq is absent there too (design §2 S4 "absent
  // in most VMs") — there is no live capture to substitute in. This is a
  // synthetic 22-policy fixture reproducing the laptop values the design
  // doc already recorded (2026-10-20): 22 policies, `intel_pstate`,
  // `powersave`, EPP `balance_performance`, mean current frequency 1.9 GHz,
  // max frequency 4.5 GHz.

  private def yoga2Policy(id: Int): Policy =
    val cur = if id % 2 == 0 then 1950000L else 1850000L // mean 1.9 GHz exactly over 22 policies
    Policy(
      id,
      curKHz = Some(cur),
      minKHz = Some(400000L),
      maxKHz = Some(4500000L),
      governor = Some("powersave"),
      driver = Some("intel_pstate"),
      epp = Some("balance_performance")
    )

  private val Yoga2: List[Policy] = (0 until 22).map(yoga2Policy).toList

  // ── CpuFreq.policyId ────────────────────────────────────────────────

  test("policyId: policy12 -> Some(12)"):
    assertEquals(CpuFreq.policyId("policy12"), Some(12))

  test("policyId: non-policy directory names -> None"):
    assertEquals(CpuFreq.policyId("cpu0"), None)
    assertEquals(CpuFreq.policyId("policy"), None)
    assertEquals(CpuFreq.policyId("policyX"), None)
    assertEquals(CpuFreq.policyId(""), None)

  // ── CpuFreq.policy ──────────────────────────────────────────────────

  test("policy: all six attribute fields read from bodies"):
    val bodies = Map(
      CpuFreq.CurFreqKey -> Some("1900000"),
      CpuFreq.MinFreqKey -> Some("400000"),
      CpuFreq.MaxFreqKey -> Some("4500000"),
      CpuFreq.GovernorKey -> Some("powersave\n"),
      CpuFreq.DriverKey -> Some("intel_pstate\n"),
      CpuFreq.EppKey -> Some("balance_performance\n")
    )
    assertEquals(
      CpuFreq.policy(3, bodies),
      Policy(3, Some(1900000L), Some(400000L), Some(4500000L), Some("powersave"), Some("intel_pstate"), Some("balance_performance")))

  test("policy: an absent key -> None for that field"):
    assertEquals(CpuFreq.policy(0, Map.empty), Policy(0, None, None, None, None, None, None))

  test("policy: an empty or non-integer body -> None for the frequency fields"):
    val bodies = Map(CpuFreq.CurFreqKey -> Some(""), CpuFreq.MinFreqKey -> Some("not-a-number"))
    val p = CpuFreq.policy(0, bodies)
    assertEquals(p.curKHz, None)
    assertEquals(p.minKHz, None)

  test("policy: an empty word body -> None, not an empty string"):
    assertEquals(CpuFreq.policy(0, Map(CpuFreq.GovernorKey -> Some(""))).governor, None)

  property("policy is total on arbitrary bodies"):
    val genBody = Gen.option(Gen.oneOf(Gen.const(""), Gen.alphaNumStr, Gen.const("not-a-number")))
    val genBodies = for
      cur <- genBody; min <- genBody; max <- genBody; gov <- genBody; drv <- genBody; epp <- genBody
    yield Map(
      CpuFreq.CurFreqKey -> cur, CpuFreq.MinFreqKey -> min, CpuFreq.MaxFreqKey -> max,
      CpuFreq.GovernorKey -> gov, CpuFreq.DriverKey -> drv, CpuFreq.EppKey -> epp)
    forAll(genBodies): bodies =>
      CpuFreq.policy(0, bodies)
      true

  // ── CpuFreqFormat.compact ───────────────────────────────────────────

  test("compact: mean of curKHz as GHz, one decimal"):
    assertEquals(CpuFreqFormat.compact(Yoga2), "1.9 GHz")

  test("compact: no defined curKHz -> empty string"):
    assertEquals(CpuFreqFormat.compact(Nil), "")
    assertEquals(CpuFreqFormat.compact(List(Policy(0, None, None, None, None, None, None))), "")

  property("compact is empty iff no policy has a defined curKHz"):
    forAll(genPolicies): ps =>
      (CpuFreqFormat.compact(ps) == "") == ps.flatMap(_.curKHz).isEmpty

  property("compact's mean lies between the min and max defined curKHz"):
    forAll(genPolicies): ps =>
      val curs = ps.flatMap(_.curKHz)
      curs.isEmpty || {
        val ghz = CpuFreqFormat.compact(ps).stripSuffix(" GHz").toDouble
        val minGhz = curs.min / 1e6
        val maxGhz = curs.max / 1e6
        ghz >= minGhz - 0.1 && ghz <= maxGhz + 0.1 // +/- one decimal's rounding slack
      }

  // ── CpuFreqFormat.detailLines ───────────────────────────────────────

  test("detailLines: max, governor, driver, epp, then policyN lines sorted by id"):
    assertEquals(
      CpuFreqFormat.detailLines(Yoga2),
      List("max 4.5 GHz", "governor powersave", "driver intel_pstate", "epp balance_performance") ++
        (0 until 22).map(i => s"policy$i ${f"${if i % 2 == 0 then 1.95 else 1.85}%.2f"} GHz").toList)

  test("detailLines: no policies -> no lines"):
    assertEquals(CpuFreqFormat.detailLines(Nil), Nil)

  test("detailLines: disagreeing governors -> governor mixed"):
    val ps = List(Yoga2(0).copy(governor = Some("powersave")), Yoga2(1).copy(governor = Some("performance")))
    assert(CpuFreqFormat.detailLines(ps).contains("governor mixed"))

  test("detailLines: a field nobody defines drops that line"):
    val ps = List(Policy(0, Some(1000000L), None, None, None, None, None))
    assertEquals(CpuFreqFormat.detailLines(ps), List("policy0 1.00 GHz"))

  // ── CpuFreqFormat.fields ────────────────────────────────────────────

  test("fields: ghz, max_ghz, governor"):
    assertEquals(CpuFreqFormat.fields(Yoga2), Map("ghz" -> "1.9", "max_ghz" -> "4.5", "governor" -> "powersave"))

  test("fields: no policies -> empty map"):
    assertEquals(CpuFreqFormat.fields(Nil), Map.empty)

  // ── Generators ──────────────────────────────────────────────────────

  private def genPolicies: Gen[List[Policy]] =
    val genKHz = Gen.option(Gen.choose(400000L, 5000000L))
    val genWord = Gen.option(Gen.oneOf("powersave", "performance", "intel_pstate", "balance_performance"))
    val genPolicy =
      for
        id  <- Gen.choose(0, 63)
        cur <- genKHz; min <- genKHz; max <- genKHz
        gov <- genWord; drv <- genWord; epp <- genWord
      yield Policy(id, cur, min, max, gov, drv, epp)
    Gen.listOf(genPolicy)
