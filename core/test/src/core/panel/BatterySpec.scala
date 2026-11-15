package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class BatterySpec extends ScalaCheckSuite:

  // ── Battery.reading ─────────────────────────────────────────────────

  test("reading: a well-formed capacity and status"):
    val r = Battery.reading(Some("87"), Some("Charging"))
    assertEquals(r, BatteryReading(Some(87), BatteryStatus.Charging))

  test("reading: trims whitespace"):
    assertEquals(Battery.reading(Some(" 42\n"), Some(" Discharging\n")),
      BatteryReading(Some(42), BatteryStatus.Discharging))

  test("reading: absent battery (desktop, no BAT* directory) is capacityPct = None"):
    assertEquals(Battery.reading(None, None), Battery.NoBattery)

  test("reading: non-integer or empty capacity body is None, never faults"):
    assertEquals(Battery.reading(Some(""), Some("Full")).capacityPct, None)
    assertEquals(Battery.reading(Some("not a number"), Some("Full")).capacityPct, None)

  test("reading: capacity out of 0..100 is None"):
    assertEquals(Battery.reading(Some("101"), None).capacityPct, None)
    assertEquals(Battery.reading(Some("-1"), None).capacityPct, None)

  test("reading: unknown or absent status is Unknown"):
    assertEquals(Battery.reading(Some("50"), Some("Sleeping")).status, BatteryStatus.Unknown)
    assertEquals(Battery.reading(Some("50"), None).status, BatteryStatus.Unknown)

  test("reading: every documented status string"):
    assertEquals(Battery.reading(None, Some("Charging")).status, BatteryStatus.Charging)
    assertEquals(Battery.reading(None, Some("Discharging")).status, BatteryStatus.Discharging)
    assertEquals(Battery.reading(None, Some("Full")).status, BatteryStatus.Full)
    assertEquals(Battery.reading(None, Some("Not charging")).status, BatteryStatus.NotCharging)

  // ── Battery.compact ─────────────────────────────────────────────────

  test("compact: no battery is \"no battery\""):
    assertEquals(Battery.compact(Battery.NoBattery), "no battery")

  test("compact: plain percentage while discharging"):
    assertEquals(Battery.compact(BatteryReading(Some(42), BatteryStatus.Discharging)), "42%")

  test("compact: + suffix while charging, = suffix when full"):
    assertEquals(Battery.compact(BatteryReading(Some(42), BatteryStatus.Charging)), "42%+")
    assertEquals(Battery.compact(BatteryReading(Some(100), BatteryStatus.Full)), "100%=")

  // ── properties ───────────────────────────────────────────────────────

  property("reading is total on arbitrary optional strings"):
    forAll(Gen.option(Gen.asciiPrintableStr), Gen.option(Gen.asciiPrintableStr)): (cap, status) =>
      Battery.reading(cap, status)
      true

  property("compact is \"no battery\" iff capacityPct is None"):
    forAll(Gen.option(Gen.choose(0, 100))): (pct: Option[Int]) =>
      val r = BatteryReading(pct, BatteryStatus.Unknown)
      (Battery.compact(r) == "no battery") == pct.isEmpty
