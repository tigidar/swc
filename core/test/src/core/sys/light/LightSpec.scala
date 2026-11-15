package core.sys.light

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class LightSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a desktop, not the laptop -- these are synthetic laptop-shaped
  // captures from the system-data inventory design §2 S13/S14 evidence rows
  // (measured 2026-10-20): one backlight device (`intel_backlight`, raw,
  // 121/400), three lock LEDs on one keyboard (`input0::{capslock,numlock,
  // scrolllock}`), a keyboard-backlight and mic-mute LED
  // (`platform::{kbd_backlight,micmute}`), an unrecognised `platform::fnlock`
  // and a vendor `phy0-led` (neither classifies).

  private val IntelBacklight: Backlight =
    Backlight.backlight("intel_backlight", Some("raw"), Some("121"), Some("400"), Some("0")).get

  private val CapsOff: Led      = Led("input0::capslock", LedFn.CapsLock, 0, 1)
  private val NumOn: Led        = Led("input0::numlock", LedFn.NumLock, 1, 1)
  private val ScrollOff: Led    = Led("input0::scrolllock", LedFn.ScrollLock, 0, 1)
  private val KbdBacklight: Led = Led("platform::kbd_backlight", LedFn.KbdBacklight, 0, 2)
  private val MicMuteOn: Led    = Led("platform::micmute", LedFn.MicMute, 1, 1)

  private val Yoga2Leds: List[Led] = List(CapsOff, NumOn, ScrollOff, KbdBacklight, MicMuteOn)

  // ── Backlight.backlight ─────────────────────────────────────────────

  test("backlight: max == 0 -> None"):
    assertEquals(Backlight.backlight("x", Some("raw"), Some("10"), Some("0"), None), None)

  test("backlight: non-integer actual/max -> None"):
    assertEquals(Backlight.backlight("x", Some("raw"), Some("abc"), Some("400"), None), None)
    assertEquals(Backlight.backlight("x", Some("raw"), Some("10"), Some("xyz"), None), None)

  test("backlight: bl_power != 0 -> powerOn = false"):
    val b = Backlight.backlight("x", Some("raw"), Some("10"), Some("400"), Some("1"))
    assertEquals(b.map(_.powerOn), Some(false))

  test("backlight: bl_power absent -> powerOn = true"):
    val b = Backlight.backlight("x", Some("raw"), Some("10"), Some("400"), None)
    assertEquals(b.map(_.powerOn), Some(true))

  test("backlight: intel_backlight fixture parses raw 121/400, powered on"):
    assertEquals(IntelBacklight.kind, BlType.Raw)
    assertEquals(IntelBacklight.actual, 121L)
    assertEquals(IntelBacklight.max, 400L)
    assertEquals(IntelBacklight.powerOn, true)

  property("backlight is total on arbitrary bodies"):
    forAll(Gen.option(Gen.asciiPrintableStr), Gen.option(Gen.asciiPrintableStr), Gen.option(Gen.asciiPrintableStr)):
      (actual, max, power) =>
        Backlight.backlight("x", None, actual, max, power)
        true

  // ── Backlight.choose ─────────────────────────────────────────────────

  test("choose: empty list -> None"):
    assertEquals(Backlight.choose(Nil), None)

  test("choose: Firmware beats Platform and Raw"):
    val fw = Backlight.backlight("fw", Some("firmware"), Some("1"), Some("2"), None).get
    val pl = Backlight.backlight("pl", Some("platform"), Some("1"), Some("2"), None).get
    val rw = Backlight.backlight("rw", Some("raw"), Some("1"), Some("2"), None).get
    assertEquals(Backlight.choose(List(rw, pl, fw)), Some(fw))

  test("choose: ties by name"):
    val a = Backlight.backlight("a", Some("raw"), Some("1"), Some("2"), None).get
    val z = Backlight.backlight("z", Some("raw"), Some("1"), Some("2"), None).get
    assertEquals(Backlight.choose(List(z, a)), Some(a))

  property("choose prefers Firmware whenever one is present"):
    forAll(Gen.nonEmptyListOf(genBacklight), genBacklight): (rest, fw0) =>
      val fw = fw0.copy(kind = BlType.Firmware)
      Backlight.choose(fw :: rest).exists(_.kind == BlType.Firmware)

  // ── Backlight.pct ─────────────────────────────────────────────────────

  test("pct: 121/400 rounds half-up to 30%"):
    assertEquals(Backlight.pct(IntelBacklight), 30)

  property("pct is always within 0..100 when actual <= max"):
    forAll(Gen.choose(0L, 1000L), Gen.choose(1L, 1000L)): (actual, max) =>
      val a = math.min(actual, max)
      val b = Backlight("x", BlType.Raw, a, max, true)
      val p = Backlight.pct(b)
      p >= 0 && p <= 100

  // ── Leds.ledFn ──────────────────────────────────────────────────────

  test("ledFn: well-known suffixes after the last ::"):
    assertEquals(Leds.ledFn("input0::capslock"), Some(LedFn.CapsLock))
    assertEquals(Leds.ledFn("input0::numlock"), Some(LedFn.NumLock))
    assertEquals(Leds.ledFn("input0::scrolllock"), Some(LedFn.ScrollLock))
    assertEquals(Leds.ledFn("platform::kbd_backlight"), Some(LedFn.KbdBacklight))
    assertEquals(Leds.ledFn("platform::micmute"), Some(LedFn.MicMute))
    assertEquals(Leds.ledFn("platform::mute"), Some(LedFn.Mute))

  test("ledFn: unrecognised suffix, no :: at all, or a vendor name -> None"):
    assertEquals(Leds.ledFn("platform::fnlock"), None)
    assertEquals(Leds.ledFn("phy0-led"), None)

  test("ledFn: matches the text after the LAST ::, not the first"):
    assertEquals(Leds.ledFn("weird::mute::kbd_backlight"), Some(LedFn.KbdBacklight))

  property("ledFn is total on arbitrary directory names"):
    forAll(Gen.asciiPrintableStr): s =>
      Leds.ledFn(s)
      true

  // ── Leds.locksOn ──────────────────────────────────────────────────────

  test("locksOn: NumLock on, Caps/Scroll off"):
    assertEquals(Leds.locksOn(Yoga2Leds), List(LedFn.NumLock))

  test("locksOn: several keyboards -- on if any device of that function is on"):
    val secondCaps = Led("input7::capslock", LedFn.CapsLock, 1, 1)
    assertEquals(Leds.locksOn(List(CapsOff, secondCaps)), List(LedFn.CapsLock))

  property("locksOn is a subset of the three lock functions"):
    forAll(Gen.listOf(genLed)): ls =>
      Leds.locksOn(ls).forall(List(LedFn.CapsLock, LedFn.NumLock, LedFn.ScrollLock).contains)

  // ── LightFormat ───────────────────────────────────────────────────────

  test("backlightCompact: None -> empty"):
    assertEquals(LightFormat.backlightCompact(None), "")

  test("backlightCompact: bl 30% for the laptop fixture"):
    assertEquals(LightFormat.backlightCompact(Some(IntelBacklight)), "bl 30%")

  test("backlightCompact: bl off while !powerOn"):
    val off = IntelBacklight.copy(powerOn = false)
    assertEquals(LightFormat.backlightCompact(Some(off)), "bl off")

  test("locksCompact: NUM only for the laptop fixture, in CAPS/NUM/SCRL order"):
    assertEquals(LightFormat.locksCompact(Yoga2Leds), "NUM")

  test("locksCompact: all three on -> CAPS NUM SCRL in that order"):
    val all = List(CapsOff.copy(brightness = 1), NumOn, ScrollOff.copy(brightness = 1))
    assertEquals(LightFormat.locksCompact(all), "CAPS NUM SCRL")

  test("locksCompact: no lock on -> empty"):
    assertEquals(LightFormat.locksCompact(List(CapsOff, ScrollOff)), "")

  property("locksCompact is empty iff no lock LED is on"):
    forAll(Gen.listOf(genLed)): ls =>
      LightFormat.locksCompact(ls).isEmpty == Leds.locksOn(ls).isEmpty

  test("detailLines: the three example lines (backlight, keyboard backlight, mic mute)"):
    val lines = LightFormat.detailLines(Some(IntelBacklight), Yoga2Leds)
    assertEquals(lines.head, "intel_backlight raw 121/400 (30%)")
    assert(lines.contains("keyboard backlight 0/2"))
    assert(lines.contains("mic mute LED on"))

  test("detailLines: lock states always shown, even all off"):
    val lines = LightFormat.detailLines(None, List(CapsOff, ScrollOff))
    assert(lines.contains("CAPS off"))
    assert(lines.contains("NUM off"))
    assert(lines.contains("SCRL off"))

  test("detailLines: no backlight device -> no backlight line, still non-empty (lock states)"):
    val lines = LightFormat.detailLines(None, Nil)
    assertEquals(lines.exists(_.contains("/")), false)
    assert(lines.nonEmpty)

  property("detailLines and fields are total on arbitrary readings"):
    forAll(Gen.option(genBacklight), Gen.listOf(genLed)): (b, ls) =>
      LightFormat.detailLines(b, ls)
      LightFormat.fields(b, ls)
      true

  test("fields: pct, caps, num for the laptop fixture"):
    assertEquals(LightFormat.fields(Some(IntelBacklight), Yoga2Leds), Map("pct" -> "30", "caps" -> "0", "num" -> "1"))

  // ── Generators ──────────────────────────────────────────────────────

  private def genBacklight: Gen[Backlight] =
    for
      name   <- Gen.alphaStr
      kind   <- Gen.oneOf(BlType.Firmware, BlType.Platform, BlType.Raw, BlType.Other)
      max    <- Gen.choose(1L, 1000L)
      actual <- Gen.choose(0L, max)
      power  <- Gen.oneOf(true, false)
    yield Backlight(name, kind, actual, max, power)

  private def genLed: Gen[Led] =
    for
      dir        <- Gen.alphaStr
      fn         <- Gen.oneOf(LedFn.CapsLock, LedFn.NumLock, LedFn.ScrollLock, LedFn.KbdBacklight, LedFn.MicMute, LedFn.Mute)
      max        <- Gen.choose(1, 100)
      brightness <- Gen.choose(0, max)
    yield Led(dir, fn, brightness, max)
