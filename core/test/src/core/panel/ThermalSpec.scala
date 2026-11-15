package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.{Arbitrary, Gen}

class ThermalSpec extends ScalaCheckSuite:

  // ── Thermal.classify ────────────────────────────────────────────────

  test("classify: x86_pkg_temp and TCPU* are Cpu"):
    assertEquals(Thermal.classify("x86_pkg_temp"), ThermalKind.Cpu)
    assertEquals(Thermal.classify("TCPU_PCI"), ThermalKind.Cpu)
    assertEquals(Thermal.classify(" x86_pkg_temp "), ThermalKind.Cpu)

  test("classify: TSKN is Skin, not Cpu"):
    assertEquals(Thermal.classify("TSKN"), ThermalKind.Skin)

  test("classify: MEM* and TMEM are Mem"):
    assertEquals(Thermal.classify("MEM0"), ThermalKind.Mem)
    assertEquals(Thermal.classify("TMEM"), ThermalKind.Mem)

  test("classify: NGFF is Disk"):
    assertEquals(Thermal.classify("NGFF"), ThermalKind.Disk)

  test("classify: INT3400 Thermal is Policy"):
    assertEquals(Thermal.classify("INT3400 Thermal"), ThermalKind.Policy)

  test("classify: anything else is Other"):
    assertEquals(Thermal.classify("iwlwifi_1"), ThermalKind.Other)
    assertEquals(Thermal.classify(""), ThermalKind.Other)

  // ── Thermal.reading ─────────────────────────────────────────────────

  test("reading: x86_pkg_temp at 55000 is ok, Cpu, 55000 milli-degrees"):
    val r = Thermal.reading(Some("x86_pkg_temp"), Some("55000"))
    assertEquals(r, ThermalReading("x86_pkg_temp", 55000, ThermalKind.Cpu, ok = true))

  test("reading: empty body is ok = false"):
    val r = Thermal.reading(Some("x86_pkg_temp"), Some(""))
    assertEquals(r.ok, false)

  test("reading: \"No data available\" body is ok = false"):
    val r = Thermal.reading(Some("iwlwifi_1"), Some("No data available"))
    assertEquals(r.ok, false)

  test("reading: absent body is ok = false"):
    assertEquals(Thermal.reading(Some("x86_pkg_temp"), None).ok, false)

  test("reading: absent type is name ? and kind Other"):
    val r = Thermal.reading(None, Some("20000"))
    assertEquals(r.name, "?")
    assertEquals(r.kind, ThermalKind.Other)

  test("reading: negative milli-degrees allowed"):
    val r = Thermal.reading(Some("TSKN"), Some("-500"))
    assertEquals(r, ThermalReading("TSKN", -500, ThermalKind.Skin, ok = true))

  // ── Thermal.detailLines ─────────────────────────────────────────────

  test("detailLines: one line per reading, ok renders °C, not-ok renders no reading"):
    val rs = List(
      ThermalReading("x86_pkg_temp", 55000, ThermalKind.Cpu, ok = true),
      ThermalReading("iwlwifi_1", 0, ThermalKind.Other, ok = false))
    assertEquals(Thermal.detailLines(rs), List("x86_pkg_temp  55°C", "iwlwifi_1  no reading"))

  test("detailLines: Policy readings sort last, relative order otherwise preserved"):
    val rs = List(
      ThermalReading("INT3400 Thermal", 20000, ThermalKind.Policy, ok = true),
      ThermalReading("x86_pkg_temp", 55000, ThermalKind.Cpu, ok = true),
      ThermalReading("TSKN", 60000, ThermalKind.Skin, ok = true))
    assertEquals(
      Thermal.detailLines(rs),
      List("x86_pkg_temp  55°C", "TSKN  60°C", "INT3400 Thermal  20°C"))

  // ── Thermal.compact ─────────────────────────────────────────────────

  test("compact: first ok Cpu reading"):
    val rs = List(
      ThermalReading("TSKN", 90000, ThermalKind.Skin, ok = true),
      ThermalReading("x86_pkg_temp", 55000, ThermalKind.Cpu, ok = true))
    assertEquals(Thermal.compact(rs), "55°C")

  test("compact: no ok Cpu reading is no reading"):
    assertEquals(Thermal.compact(Nil), "no reading")
    assertEquals(
      Thermal.compact(List(ThermalReading("x86_pkg_temp", 55000, ThermalKind.Cpu, ok = false))),
      "no reading")

  test("compact: INT3400 Thermal (Policy) is never selected"):
    val rs = List(ThermalReading("INT3400 Thermal", 20000, ThermalKind.Policy, ok = true))
    assertEquals(Thermal.compact(rs), "no reading")

  // ── rounding ─────────────────────────────────────────────────────────

  test("compact: rounds half-up, including negative values"):
    assertEquals(Thermal.compact(List(ThermalReading("x86_pkg_temp", 54500, ThermalKind.Cpu, ok = true))), "55°C")
    assertEquals(Thermal.compact(List(ThermalReading("x86_pkg_temp", -5500, ThermalKind.Cpu, ok = true))), "-6°C")

  // ── Thermal.level ────────────────────────────────────────────────────

  test("level: Cpu thresholds at 70/85 °C"):
    assertEquals(Thermal.level(ThermalReading("x86_pkg_temp", 69999, ThermalKind.Cpu, ok = true)), ThermalLevel.Normal)
    assertEquals(Thermal.level(ThermalReading("x86_pkg_temp", 70000, ThermalKind.Cpu, ok = true)), ThermalLevel.Warm)
    assertEquals(Thermal.level(ThermalReading("x86_pkg_temp", 84999, ThermalKind.Cpu, ok = true)), ThermalLevel.Warm)
    assertEquals(Thermal.level(ThermalReading("x86_pkg_temp", 85000, ThermalKind.Cpu, ok = true)), ThermalLevel.Hot)

  test("level: every other kind, or !ok, is Neutral"):
    assertEquals(Thermal.level(ThermalReading("TSKN", 90000, ThermalKind.Skin, ok = true)), ThermalLevel.Neutral)
    assertEquals(Thermal.level(ThermalReading("x86_pkg_temp", 90000, ThermalKind.Cpu, ok = false)), ThermalLevel.Neutral)

  // ── properties ───────────────────────────────────────────────────────

  property("classify is total on arbitrary strings"):
    forAll: (s: String) =>
      Thermal.classify(s)
      true

  property("reading is total on arbitrary optional strings"):
    forAll(Gen.option(Gen.asciiPrintableStr), Gen.option(Gen.asciiPrintableStr)): (typeName, tempBody) =>
      Thermal.reading(typeName, tempBody)
      true

  given Arbitrary[ThermalKind] = Arbitrary(Gen.oneOf(
    ThermalKind.Cpu, ThermalKind.Skin, ThermalKind.Mem, ThermalKind.Disk, ThermalKind.Policy, ThermalKind.Other))

  given Arbitrary[ThermalReading] = Arbitrary(
    for
      name  <- Gen.alphaNumStr
      milli <- Gen.choose(-50000, 150000)
      kind  <- Arbitrary.arbitrary[ThermalKind]
      ok    <- Gen.oneOf(true, false)
    yield ThermalReading(name, milli, kind, ok))

  property("compact is \"no reading\" iff there is no ok Cpu reading"):
    forAll: (rs: List[ThermalReading]) =>
      val hasOkCpu = rs.exists(r => r.ok && r.kind == ThermalKind.Cpu)
      (Thermal.compact(rs) == "no reading") != hasOkCpu

  property("level is monotone in milliDegrees for Cpu"):
    forAll(Gen.choose(-50000, 150000), Gen.choose(-50000, 150000)): (a, b) =>
      (a <= b) ==> {
        def rank(l: ThermalLevel): Int = l match
          case ThermalLevel.Normal  => 0
          case ThermalLevel.Warm    => 1
          case ThermalLevel.Hot     => 2
          case ThermalLevel.Neutral => -1
        val la = Thermal.level(ThermalReading("x86_pkg_temp", a, ThermalKind.Cpu, ok = true))
        val lb = Thermal.level(ThermalReading("x86_pkg_temp", b, ThermalKind.Cpu, ok = true))
        rank(la) <= rank(lb)
      }
