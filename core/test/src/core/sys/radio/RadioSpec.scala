package core.sys.radio

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class RadioSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a desktop, not the laptop -- the laptop fixture below is a
  // synthetic capture from the system-data inventory design §2 S18
  // evidence row (measured 2026-10-20): four rfkill entries, `wlan` x2
  // (`ideapad_wlan`, `phy0`), `bluetooth` x2 (`ideapad_bluetooth`,
  // `hci0`), all `soft=1`; adapters `hci0` (bluetooth), `wlp0s20f3` (wifi).

  private val Yoga2Kills: List[Kill] = List(
    Kill(0, RadioType.Wlan, "ideapad_wlan", soft = true, hard = false),
    Kill(1, RadioType.Wlan, "phy0", soft = true, hard = false),
    Kill(2, RadioType.Bluetooth, "ideapad_bluetooth", soft = true, hard = false),
    Kill(3, RadioType.Bluetooth, "hci0", soft = true, hard = false)
  )
  private val Yoga2Adapters: Adapters = Adapters(bluetooth = List("hci0"), wifi = List("wlp0s20f3"))

  // ── Rfkill.kill ─────────────────────────────────────────────────────

  test("kill: a valid rfkillN entry parses"):
    val k = Rfkill.kill("rfkill1", Some("wlan\n"), Some("phy0\n"), Some("1\n"), Some("0\n"))
    assertEquals(k, Some(Kill(1, RadioType.Wlan, "phy0", soft = true, hard = false)))

  test("kill: a non-rfkillN directory name -> None"):
    assertEquals(Rfkill.kill("platform", Some("wlan"), Some("x"), Some("0"), Some("0")), None)
    assertEquals(Rfkill.kill("rfkill", Some("wlan"), Some("x"), Some("0"), Some("0")), None)

  test("kill: a non-0/1 soft or hard body -> None"):
    assertEquals(Rfkill.kill("rfkill0", Some("wlan"), Some("x"), Some("2"), Some("0")), None)
    assertEquals(Rfkill.kill("rfkill0", Some("wlan"), Some("x"), Some("0"), Some("yes")), None)

  test("kill: a missing soft or hard body -> None"):
    assertEquals(Rfkill.kill("rfkill0", Some("wlan"), Some("x"), None, Some("0")), None)
    assertEquals(Rfkill.kill("rfkill0", Some("wlan"), Some("x"), Some("0"), None), None)

  test("kill: an unrecognised or missing type -> Other"):
    assertEquals(Rfkill.kill("rfkill0", Some("wimax"), Some("x"), Some("0"), Some("0")).map(_.kind), Some(RadioType.Other))
    assertEquals(Rfkill.kill("rfkill0", None, Some("x"), Some("0"), Some("0")).map(_.kind), Some(RadioType.Other))

  property("kill is total on arbitrary arguments"):
    forAll(
      Gen.asciiPrintableStr,
      Gen.option(Gen.asciiPrintableStr),
      Gen.option(Gen.asciiPrintableStr),
      Gen.option(Gen.asciiPrintableStr),
      Gen.option(Gen.asciiPrintableStr)
    ): (dir, typ, name, soft, hard) =>
      Rfkill.kill(dir, typ, name, soft, hard)
      true

  // ── Rfkill.blocked / hardBlocked ────────────────────────────────────

  test("blocked: laptop fixture -- wlan and bluetooth both blocked"):
    assertEquals(Rfkill.blocked(Yoga2Kills, RadioType.Wlan), Some(true))
    assertEquals(Rfkill.blocked(Yoga2Kills, RadioType.Bluetooth), Some(true))

  test("blocked: no entry of that type -> None"):
    assertEquals(Rfkill.blocked(Yoga2Kills, RadioType.Wwan), None)

  test("blocked: any matching entry blocked is enough (platform switch + device pair)"):
    val ks = List(Kill(0, RadioType.Wlan, "ideapad_wlan", soft = true, hard = false), Kill(1, RadioType.Wlan, "phy0", soft = false, hard = false))
    assertEquals(Rfkill.blocked(ks, RadioType.Wlan), Some(true))

  test("hardBlocked: soft-only entries -> false"):
    assertEquals(Rfkill.hardBlocked(Yoga2Kills, RadioType.Wlan), Some(false))

  test("hardBlocked: a hard entry -> true"):
    val ks = List(Kill(0, RadioType.Wlan, "phy0", soft = true, hard = true))
    assertEquals(Rfkill.hardBlocked(ks, RadioType.Wlan), Some(true))

  // ── RadioFormat.compact ─────────────────────────────────────────────

  test("compact: laptop fixture -- both present types blocked -> airplane"):
    assertEquals(RadioFormat.compact(Yoga2Kills, Yoga2Adapters), "airplane")

  test("compact: wifi unblocked, bluetooth blocked -> bt off"):
    val ks = List(
      Kill(0, RadioType.Wlan, "phy0", soft = false, hard = false),
      Kill(1, RadioType.Bluetooth, "hci0", soft = true, hard = false)
    )
    assertEquals(RadioFormat.compact(ks, Yoga2Adapters), "bt off")

  test("compact: wifi blocked, bluetooth unblocked -> wifi off"):
    val ks = List(
      Kill(0, RadioType.Wlan, "phy0", soft = true, hard = false),
      Kill(1, RadioType.Bluetooth, "hci0", soft = false, hard = false)
    )
    assertEquals(RadioFormat.compact(ks, Yoga2Adapters), "wifi off")

  test("compact: neither blocked -> empty"):
    val ks = List(
      Kill(0, RadioType.Wlan, "phy0", soft = false, hard = false),
      Kill(1, RadioType.Bluetooth, "hci0", soft = false, hard = false)
    )
    assertEquals(RadioFormat.compact(ks, Yoga2Adapters), "")

  test("compact: no adapters at all -> empty, even with a stale rfkill entry"):
    val ks = List(Kill(0, RadioType.Wlan, "phy0", soft = true, hard = false))
    assertEquals(RadioFormat.compact(ks, Adapters(Nil, Nil)), "")

  test("compact: a hard block appends (switch)"):
    val ks = List(
      Kill(0, RadioType.Wlan, "phy0", soft = true, hard = true),
      Kill(1, RadioType.Bluetooth, "hci0", soft = false, hard = false)
    )
    assertEquals(RadioFormat.compact(ks, Yoga2Adapters), "wifi off (switch)")

  property("compact is empty iff no present Wlan/Bluetooth entry is blocked"):
    forAll(genKills, genAdapters): (ks, adapters) =>
      val wb = adapters.wifi.nonEmpty && Rfkill.blocked(ks, RadioType.Wlan).getOrElse(false)
      val bb = adapters.bluetooth.nonEmpty && Rfkill.blocked(ks, RadioType.Bluetooth).getOrElse(false)
      RadioFormat.compact(ks, adapters).isEmpty == !(wb || bb)

  property("compact, detailLines and fields are total on arbitrary readings"):
    forAll(genKills, genAdapters): (ks, adapters) =>
      RadioFormat.compact(ks, adapters)
      RadioFormat.detailLines(ks, adapters)
      RadioFormat.fields(ks, adapters)
      true

  // ── RadioFormat.detailLines ─────────────────────────────────────────

  test("detailLines: laptop fixture -- kill lines then adapter lines"):
    val lines = RadioFormat.detailLines(Yoga2Kills, Yoga2Adapters)
    assertEquals(lines.head, "wlan ideapad_wlan soft-blocked")
    assert(lines.contains("bluetooth adapter hci0"))
    assert(lines.contains("wifi adapter wlp0s20f3"))

  test("detailLines: unblocked entry -> unblocked"):
    val ks = List(Kill(0, RadioType.Wlan, "phy0", soft = false, hard = false))
    assertEquals(RadioFormat.detailLines(ks, Adapters(Nil, Nil)), List("wlan phy0 unblocked"))

  // ── RadioFormat.fields ──────────────────────────────────────────────

  test("fields: laptop fixture"):
    assertEquals(RadioFormat.fields(Yoga2Kills, Yoga2Adapters), Map("airplane" -> "1", "wifi" -> "1", "bt" -> "1"))

  test("fields: wifi unblocked, bluetooth blocked"):
    val ks = List(
      Kill(0, RadioType.Wlan, "phy0", soft = false, hard = false),
      Kill(1, RadioType.Bluetooth, "hci0", soft = true, hard = false)
    )
    assertEquals(RadioFormat.fields(ks, Yoga2Adapters), Map("airplane" -> "0", "wifi" -> "0", "bt" -> "1"))

  // ── Generators ──────────────────────────────────────────────────────

  private def genRadioType: Gen[RadioType] = Gen.oneOf(RadioType.values.toList)

  private def genKill: Gen[Kill] =
    for
      index <- Gen.choose(0, 8)
      kind  <- genRadioType
      name  <- Gen.oneOf("phy0", "hci0", "ideapad_wlan", "ideapad_bluetooth")
      soft  <- Gen.oneOf(true, false)
      hard  <- Gen.oneOf(true, false)
    yield Kill(index, kind, name, soft, hard)

  private def genKills: Gen[List[Kill]] = Gen.listOf(genKill)

  private def genAdapters: Gen[Adapters] =
    for
      bluetooth <- Gen.listOf(Gen.oneOf("hci0", "hci1"))
      wifi      <- Gen.listOf(Gen.oneOf("wlp0s20f3", "wlan0"))
    yield Adapters(bluetooth, wifi)
