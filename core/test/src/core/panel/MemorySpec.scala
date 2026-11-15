package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class MemorySpec extends ScalaCheckSuite:

  private val sample =
    """MemTotal:       16000000 kB
      |MemFree:         2000000 kB
      |MemAvailable:    8000000 kB
      |Buffers:          100000 kB
      |Cached:          500000 kB
      |""".stripMargin

  // ── Memory.reading ──────────────────────────────────────────────────

  test("reading: prefers MemAvailable over MemFree"):
    assertEquals(Memory.reading(Some(sample)), MemoryReading(Some(50)))

  test("reading: falls back to MemFree when MemAvailable is absent (kernel < 3.14)"):
    val text = "MemTotal: 1000000 kB\nMemFree: 250000 kB\n"
    assertEquals(Memory.reading(Some(text)), MemoryReading(Some(75)))

  test("reading: unreadable source is None, never faults"):
    assertEquals(Memory.reading(None), MemoryReading(None))

  test("reading: missing MemTotal is None"):
    assertEquals(Memory.reading(Some("MemFree: 1000 kB\n")), MemoryReading(None))

  test("reading: MemTotal of zero is None (no division by zero)"):
    assertEquals(Memory.reading(Some("MemTotal: 0 kB\nMemFree: 0 kB\n")), MemoryReading(None))

  test("reading: malformed lines are dropped, well-formed ones still parse"):
    val text = "not a meminfo line\nMemTotal: 1000 kB\nHugePages_Total:       0\nMemAvailable: 400 kB\n"
    assertEquals(Memory.reading(Some(text)), MemoryReading(Some(60)))

  // ── Memory.compact ──────────────────────────────────────────────────

  test("compact: a percentage"):
    assertEquals(Memory.compact(MemoryReading(Some(62))), "62%")

  test("compact: no reading when unreadable"):
    assertEquals(Memory.compact(MemoryReading(None)), "no reading")

  // ── properties ───────────────────────────────────────────────────────

  property("reading is total on arbitrary optional strings"):
    forAll(Gen.option(Gen.asciiPrintableStr)): (text: Option[String]) =>
      Memory.reading(text)
      true

  property("usedPct, when present, is always 0..100"):
    forAll(Gen.choose(1L, 1000000000L), Gen.choose(0L, 2000000000L)): (total, free) =>
      val text = s"MemTotal: $total kB\nMemFree: $free kB\n"
      Memory.reading(Some(text)).usedPct.forall(p => p >= 0 && p <= 100)

  property("compact is \"no reading\" iff usedPct is None"):
    forAll(Gen.option(Gen.choose(0, 100))): (pct: Option[Int]) =>
      (Memory.compact(MemoryReading(pct)) == "no reading") == pct.isEmpty
