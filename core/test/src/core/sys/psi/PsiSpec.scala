package core.sys.psi

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class PsiSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a desktop, which has PSI available but mostly idle — these
  // are synthetic laptop-shaped captures (2026-10-20) for all four files,
  // `io`'s `avg10=3.40` chosen so `compact` demonstrates the ticket's own
  // `psi 3%` example.

  private val Cpu: String =
    """some avg10=0.00 avg60=0.00 avg300=0.00 total=193938
      |full avg10=0.00 avg60=0.00 avg300=0.00 total=0
      |""".stripMargin

  private val Memory: String =
    """some avg10=0.00 avg60=0.02 avg300=0.01 total=58923
      |full avg10=0.00 avg60=0.00 avg300=0.00 total=12044
      |""".stripMargin

  private val Io: String =
    """some avg10=3.40 avg60=2.10 avg300=1.05 total=2918293
      |full avg10=1.20 avg60=0.80 avg300=0.40 total=1823712
      |""".stripMargin

  // irq (6.1+): no `some` line.
  private val Irq: String =
    """full avg10=0.00 avg60=0.00 avg300=0.00 total=0
      |""".stripMargin

  private def pressure(r: Resource, text: String): Pressure = Psi.parse(r, text).get

  private val AllFour: List[Pressure] =
    List(pressure(Resource.Cpu, Cpu), pressure(Resource.Memory, Memory), pressure(Resource.Io, Io), pressure(Resource.Irq, Irq))

  // ── Psi.parse ───────────────────────────────────────────────────────

  test("parse: cpu fixture has both some and full, both zero"):
    val p = pressure(Resource.Cpu, Cpu)
    assertEquals(p.resource, Resource.Cpu)
    assertEquals(p.some, Some(PsiLine(0.00, 0.00, 0.00, 193938L)))
    assertEquals(p.full, Some(PsiLine(0.00, 0.00, 0.00, 0L)))

  test("parse: io fixture's some.avg10 is 3.40"):
    val p = pressure(Resource.Io, Io)
    assertEquals(p.some.map(_.avg10), Some(3.40))

  test("parse: irq fixture has only full, no some"):
    val p = pressure(Resource.Irq, Irq)
    assertEquals(p.some, None)
    assertEquals(p.full, Some(PsiLine(0.00, 0.00, 0.00, 0L)))

  test("parse: keys in any order parse the same"):
    val shuffled = "some total=58923 avg300=0.01 avg10=0.00 avg60=0.02\n"
    assertEquals(Psi.parse(Resource.Memory, shuffled).flatMap(_.some), Some(PsiLine(0.00, 0.02, 0.01, 58923L)))

  test("parse: a some line missing a key is dropped"):
    val missingAvg300 = "some avg10=0.00 avg60=0.00 total=0\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
    val p = Psi.parse(Resource.Cpu, missingAvg300).get
    assertEquals(p.some, None)
    assert(p.full.isDefined)

  test("parse: no valid line -> None"):
    assertEquals(Psi.parse(Resource.Cpu, "garbage\nnot a psi line\n"), None)
    assertEquals(Psi.parse(Resource.Cpu, ""), None)

  property("parse is total on arbitrary text"):
    forAll(Gen.oneOf(Resource.Cpu, Resource.Memory, Resource.Io, Resource.Irq), Gen.asciiPrintableStr): (r, text) =>
      Psi.parse(r, text)
      true

  // ── PsiFormat ───────────────────────────────────────────────────────

  test("compact: psi 3% is the rounded max some.avg10 over cpu/memory/io, ignoring irq"):
    assertEquals(PsiFormat.compact(AllFour), "psi 3%")

  test("compact: no reading -> empty (zero width)"):
    assertEquals(PsiFormat.compact(Nil), "")

  test("compact: only irq present -> empty"):
    assertEquals(PsiFormat.compact(List(pressure(Resource.Irq, Irq))), "")

  test("detailLines: cpu shows only some, memory/io show some and full, irq shows only full"):
    assertEquals(
      PsiFormat.detailLines(AllFour),
      List(
        "cpu     some 0.00 0.00 0.00",
        "memory  some 0.00 0.02 0.01 full 0.00 0.00 0.00",
        "io      some 3.40 2.10 1.05 full 1.20 0.80 0.40",
        "irq     full 0.00 0.00 0.00"
      )
    )

  test("fields: cpu/memory/io some.avg10, rounded"):
    assertEquals(PsiFormat.fields(AllFour), Map("cpu" -> "0", "memory" -> "0", "io" -> "3"))

  test("fields: no readings -> all zero"):
    assertEquals(PsiFormat.fields(Nil), Map("cpu" -> "0", "memory" -> "0", "io" -> "0"))

  property("compact is empty iff no some line among cpu/memory/io"):
    forAll(Gen.listOf(genPressure)): ps =>
      val hasSome = ps.exists(p => p.resource != Resource.Irq && p.some.isDefined)
      PsiFormat.compact(ps).isEmpty != hasSome

  property("compact and detailLines are total on arbitrary pressure lists"):
    forAll(Gen.listOf(genPressure)): ps =>
      PsiFormat.compact(ps)
      PsiFormat.detailLines(ps)
      PsiFormat.fields(ps)
      true

  // ── Generators ──────────────────────────────────────────────────────

  private def genLine: Gen[PsiLine] =
    for
      a10  <- Gen.choose(0.0, 100.0)
      a60  <- Gen.choose(0.0, 100.0)
      a300 <- Gen.choose(0.0, 100.0)
      tot  <- Gen.choose(0L, 1_000_000_000L)
    yield PsiLine(a10, a60, a300, tot)

  private def genPressure: Gen[Pressure] =
    for
      r    <- Gen.oneOf(Resource.Cpu, Resource.Memory, Resource.Io, Resource.Irq)
      some <- Gen.option(genLine)
      full <- Gen.option(genLine)
    yield Pressure(r, some, full)
