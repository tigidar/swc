package core.sys.hwmon

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class HwmonSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a desktop, not the laptop — this is a synthetic laptop-shaped
  // 8-chip capture from the system-data-inventory design §2 S11 evidence
  // row (measured 2026-10-20): nvme, acpitz, ADP1, BAT0, coretemp, two
  // ucsi_source_psy chips, iwlwifi_1 (its `temp1_input` unreadable, as
  // noted there).

  private def body(s: String): Option[String] = Some(s)
  private val unreadable: Option[String]       = None

  private val Nvme: Chip = Hwmon.chip(
    "/sys/class/hwmon/hwmon0", "nvme", Some("/sys/devices/pci0000:00/0000:00:1d.0/0000:3d:00.0/nvme/nvme0"),
    Map("temp1_input" -> body("35850"), "temp1_label" -> body("Composite"),
      "temp1_max" -> body("83850"), "temp1_crit" -> body("84850")))

  private val Acpitz: Chip = Hwmon.chip(
    "/sys/class/hwmon/hwmon1", "acpitz", Some("/sys/devices/virtual/thermal/thermal_zone0"),
    Map("temp1_input" -> body("27800")))

  private val Adp1: Chip = Hwmon.chip(
    "/sys/class/hwmon/hwmon2", "ADP1", Some("/sys/devices/LNXSYSTM:00/LNXSYBUS:00/ACPI0003:00/power_supply/ADP1"),
    Map("in0_input" -> body("20000")))

  private val Bat0: Chip = Hwmon.chip(
    "/sys/class/hwmon/hwmon3", "BAT0", Some("/sys/devices/LNXSYSTM:00/LNXSYBUS:00/PNP0C0A:00/power_supply/BAT0"),
    Map("curr1_input" -> body("1500")))

  private val Coretemp: Chip = Hwmon.chip(
    "/sys/class/hwmon/hwmon4", "coretemp", Some("/sys/devices/platform/coretemp.0"),
    Map(
      "temp1_input" -> body("42000"), "temp1_label" -> body("Package id 0"), "temp1_crit" -> body("105000"),
      "temp2_input" -> body("40000"), "temp2_label" -> body("Core 0"),
      "temp3_input" -> body("41000"), "temp3_label" -> body("Core 4")
    ))

  private val UcsiSourcePsy0: Chip = Hwmon.chip(
    "/sys/class/hwmon/hwmon5", "ucsi_source_psy_0",
    Some("/sys/devices/pci0000:00/0000:00:0d.0/usb1/1-1/1-1:1.0/power_supply/ucsi-source-psy-USBC000:001"),
    Map("in0_input" -> body("5000")))

  private val UcsiSourcePsy1: Chip = Hwmon.chip(
    "/sys/class/hwmon/hwmon6", "ucsi_source_psy_1",
    Some("/sys/devices/pci0000:00/0000:00:0d.0/usb2/2-1/2-1:1.0/power_supply/ucsi-source-psy-USBC000:002"),
    Map("in0_input" -> body("5000")))

  private val Iwlwifi1: Chip = Hwmon.chip(
    "/sys/class/hwmon/hwmon7", "iwlwifi_1", Some("/sys/devices/pci0000:00/0000:00:1c.4/0000:04:00.0"),
    Map("temp1_input" -> unreadable))

  private val Yoga2: List[Chip] =
    List(Nvme, Acpitz, Adp1, Bat0, Coretemp, UcsiSourcePsy0, UcsiSourcePsy1, Iwlwifi1)

  // nct6775-style synthetic fan chip: a disabled fan0 alongside a real fan1 (the laptop has none).
  private val FanChip: Chip = Hwmon.chip(
    "/sys/class/hwmon/hwmon8", "nct6775", None,
    Map("fan1_input" -> body("0"), "fan1_enable" -> body("0"), "fan2_input" -> body("2400")))

  // ── Hwmon.channelFile ───────────────────────────────────────────────

  test("channelFile: fan2_input -> (Fan, 2, input)"):
    assertEquals(Hwmon.channelFile("fan2_input"), Some((ChanKind.Fan, 2, "input")))

  test("channelFile: unknown prefixes are None"):
    assertEquals(Hwmon.channelFile("pwm1"), None)
    assertEquals(Hwmon.channelFile("intrusion0_alarm"), None)
    assertEquals(Hwmon.channelFile("name"), None)
    assertEquals(Hwmon.channelFile("device"), None)

  property("channelFile is total on arbitrary strings"):
    forAll(Gen.asciiPrintableStr): s =>
      Hwmon.channelFile(s)
      true

  // ── Hwmon.chip ──────────────────────────────────────────────────────

  test("chip: nvme has one Temp channel, labelled, with max and crit"):
    assertEquals(Nvme.channels, List(Channel(ChanKind.Temp, 1, Some("Composite"), 35850L, Some(83850L), Some(84850L))))

  test("chip: coretemp's three temps sort by index, each labelled"):
    assertEquals(
      Coretemp.channels,
      List(
        Channel(ChanKind.Temp, 1, Some("Package id 0"), 42000L, None, Some(105000L)),
        Channel(ChanKind.Temp, 2, Some("Core 0"), 40000L, None, None),
        Channel(ChanKind.Temp, 3, Some("Core 4"), 41000L, None, None)
      ))

  test("chip: fan1 is dropped (enable == 0), fan2 survives"):
    assertEquals(FanChip.channels, List(Channel(ChanKind.Fan, 2, None, 2400L, None, None)))

  test("chip: an unreadable sole _input leaves no channel"):
    assertEquals(Iwlwifi1.channels, Nil)

  test("chip: a _fault == 1 channel is dropped"):
    val c = Hwmon.chip("/x", "x", None, Map("temp1_input" -> body("1000"), "temp1_fault" -> body("1")))
    assertEquals(c.channels, Nil)

  test("chip: a non-integer _input leaves no channel"):
    val c = Hwmon.chip("/x", "x", None, Map("temp1_input" -> body("not-a-number")))
    assertEquals(c.channels, Nil)

  property("chip is total on arbitrary bodies"):
    forAll(Gen.mapOf(Gen.zip(Gen.asciiPrintableStr, Gen.option(Gen.asciiPrintableStr)))): bodies =>
      Hwmon.chip("/x", "x", None, bodies)
      true

  // ── HwmonFilter.real ────────────────────────────────────────────────

  test("real: drops every power_supply/thermal_zone mirror and the empty iwlwifi_1, keeping nvme and coretemp"):
    assertEquals(HwmonFilter.real(Yoga2), List(Nvme, Coretemp))

  property("real never returns a chip whose devicePath contains /power_supply/"):
    forAll(genChip): c =>
      HwmonFilter.real(List(c)).forall(!_.devicePath.exists(_.contains("/power_supply/")))

  property("real never returns a chip with no channel"):
    forAll(genChip): c =>
      HwmonFilter.real(List(c)).forall(_.channels.nonEmpty)

  // ── HwmonFormat ─────────────────────────────────────────────────────

  test("compact: no Fan channel among the laptop's real chips -> empty (zero width)"):
    assertEquals(HwmonFormat.compact(HwmonFilter.real(Yoga2)), "")

  test("compact: the highest Fan value, formatted"):
    assertEquals(HwmonFormat.compact(List(FanChip)), "2400 rpm")

  test("detailLines: nvme and coretemp only, each channel on its own indented line"):
    assertEquals(
      HwmonFormat.detailLines(HwmonFilter.real(Yoga2)),
      List(
        "nvme",
        "  Composite  36°C",
        "coretemp",
        "  Package id 0  42°C",
        "  Core 0  40°C",
        "  Core 4  41°C"
      ))

  test("fields: fan and fans, the laptop has none"):
    assertEquals(HwmonFormat.fields(HwmonFilter.real(Yoga2)), Map("fan" -> "0", "fans" -> "0"))

  test("fields: fan and fans with a fan chip"):
    assertEquals(HwmonFormat.fields(List(FanChip)), Map("fan" -> "2400", "fans" -> "1"))

  test("gpuOf: no card matches a chip's devicePath -> None (the laptop's integrated i915)"):
    assertEquals(HwmonFormat.gpuOf(Nvme, Map("card1" -> "/sys/devices/pci0000:00/0000:00:02.0/drm/card1")), None)

  test("gpuOf: a card whose device link equals the chip's devicePath"):
    val drmCards = Map("card1" -> Nvme.devicePath.get)
    assertEquals(HwmonFormat.gpuOf(Nvme, drmCards), Some("card1"))

  property("compact is empty iff no Fan channel among the input chips"):
    forAll(Gen.listOf(genChip)): chips =>
      val hasFan = chips.exists(_.channels.exists(_.kind == ChanKind.Fan))
      HwmonFormat.compact(chips).isEmpty != hasFan

  property("compact, detailLines and fields are total on arbitrary chip lists"):
    forAll(Gen.listOf(genChip)): chips =>
      HwmonFormat.compact(chips)
      HwmonFormat.detailLines(chips)
      HwmonFormat.fields(chips)
      true

  // ── Generators ──────────────────────────────────────────────────────

  private def genChannel: Gen[Channel] =
    for
      kind  <- Gen.oneOf(ChanKind.Temp, ChanKind.Fan, ChanKind.In, ChanKind.Curr, ChanKind.Power, ChanKind.Energy)
      index <- Gen.choose(0, 9)
      label <- Gen.option(Gen.alphaStr)
      value <- Gen.choose(0L, 1_000_000L)
      max   <- Gen.option(Gen.choose(0L, 1_000_000L))
      crit  <- Gen.option(Gen.choose(0L, 1_000_000L))
    yield Channel(kind, index, label, value, max, crit)

  private def genChip: Gen[Chip] =
    for
      dir     <- Gen.alphaStr
      name    <- Gen.alphaStr
      devicePath <- Gen.option(Gen.oneOf("/sys/devices/platform/x", "/sys/devices/.../power_supply/BAT0", "/sys/devices/virtual/thermal/thermal_zone0"))
      channels <- Gen.listOf(genChannel)
    yield Chip(dir, name, devicePath, channels)
