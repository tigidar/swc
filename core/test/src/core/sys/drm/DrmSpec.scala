package core.sys.drm

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class DrmSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a desktop, not the laptop -- six connectors and the EDID base
  // block are synthetic laptop-shaped captures from the system-data
  // inventory design §2 S15/S16 evidence row (measured 2026-10-20):
  // card1-eDP-1 connected 1920x1200, five disconnected (HDMI-A-1,
  // DP-1..DP-4); i915 8086:7d55, runtime active.

  /** `card1-eDP-1`'s EDID base block: header, manufacturer id `SDC`
    * (bytes 8-9), one `0xFE` text descriptor at offset 72 holding
    * `ATNA40CT01-0`, the other three descriptors left zero. */
  private val Yoga2EdidHex =
    "00 FF FF FF FF FF FF 00 4C 83 00 00 00 00 00 00 " +
    "00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 " +
    "00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 " +
    "00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 " +
    "00 00 00 00 00 00 00 00 00 00 00 FE 00 41 54 4E " +
    "41 34 30 43 54 30 31 2D 30 0A 00 00 00 00 00 00 " +
    "00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 " +
    "00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00"

  private def hexBytes(s: String): Array[Byte] =
    s.split("\\s+").filter(_.nonEmpty).map(b => Integer.parseInt(b, 16).toByte)

  private val Yoga2Edid: Array[Byte] = hexBytes(Yoga2EdidHex)

  // zero out the 0xFE text descriptor (offset 72, bytes 72-89) -- PNP-id-only fixture
  private val NoTextEdid: Array[Byte] =
    val a = Yoga2Edid.clone()
    (72 until 90).foreach(i => a(i) = 0)
    a

  private val EDp1: Connector =
    Drm.connector("card1", "eDP-1", Some("connected"), Some("enabled"), Some("On"), Some("1920x1200\n1680x1050\n"), Some("ATNA40CT01-0"))

  private val DisconnectedNames = List("HDMI-A-1", "DP-1", "DP-2", "DP-3", "DP-4")
  private val Disconnected: List[Connector] =
    DisconnectedNames.map(n => Drm.connector("card1", n, Some("disconnected"), Some("disabled"), Some("Off"), Some(""), None))

  private val Yoga2Connectors: List[Connector] = EDp1 :: Disconnected

  private val I915: Gpu = Gpu("card1", 0x8086, 0x7d55, Some("i915"), bootVga = true, runtime = Some("active"), hwmon = None)

  // ── Drm.connectorName ──────────────────────────────────────────────

  test("connectorName: card1-eDP-1 -> (card1, eDP-1)"):
    assertEquals(Drm.connectorName("card1-eDP-1"), Some(("card1", "eDP-1")))

  test("connectorName: HDMI-A-1 keeps its internal dash"):
    assertEquals(Drm.connectorName("card1-HDMI-A-1"), Some(("card1", "HDMI-A-1")))

  test("connectorName: a bare card dir, renderD128, version -> None"):
    assertEquals(Drm.connectorName("card1"), None)
    assertEquals(Drm.connectorName("renderD128"), None)
    assertEquals(Drm.connectorName("version"), None)

  property("connectorName is total on arbitrary directory names"):
    forAll(Gen.asciiPrintableStr): s =>
      Drm.connectorName(s)
      true

  // ── Drm.connector ───────────────────────────────────────────────────

  test("connector: eDP-1 fixture is connected, enabled, dpms on, mode and monitor set"):
    assertEquals(EDp1.connected, true)
    assertEquals(EDp1.enabled, true)
    assertEquals(EDp1.dpmsOn, Some(true))
    assertEquals(EDp1.preferredMode, Some("1920x1200"))
    assertEquals(EDp1.monitor, Some("ATNA40CT01-0"))

  test("connector: status unknown -> connected = false"):
    val c = Drm.connector("card1", "DP-5", Some("unknown"), Some("disabled"), None, None, None)
    assertEquals(c.connected, false)

  test("connector: unreadable status -> connected = false"):
    val c = Drm.connector("card1", "DP-5", None, None, None, None, None)
    assertEquals(c.connected, false)

  property("connector is total on arbitrary bodies"):
    forAll(Gen.option(Gen.asciiPrintableStr), Gen.option(Gen.asciiPrintableStr), Gen.option(Gen.asciiPrintableStr), Gen.option(Gen.asciiPrintableStr)):
      (status, enabled, dpms, modes) =>
        Drm.connector("card1", "x", status, enabled, dpms, modes, None)
        true

  // ── Edid.monitorName ────────────────────────────────────────────────

  test("monitorName: laptop fixture decodes the 0xFE text descriptor"):
    assertEquals(Edid.monitorName(Yoga2Edid), Some("ATNA40CT01-0"))

  test("monitorName: no text descriptor -> falls back to the PNP id (SDC)"):
    assertEquals(Edid.monitorName(NoTextEdid), Some("SDC"))

  test("monitorName: fewer than 128 bytes -> None"):
    assertEquals(Edid.monitorName(Yoga2Edid.take(100)), None)

  test("monitorName: missing header -> None"):
    val a = Yoga2Edid.clone()
    a(1) = 0
    assertEquals(Edid.monitorName(a), None)

  test("monitorName: empty array -> None"):
    assertEquals(Edid.monitorName(Array.empty[Byte]), None)

  private def genByte: Gen[Byte] = Gen.choose(0, 255).map(_.toByte)

  property("monitorName is total on arbitrary byte arrays"):
    forAll(Gen.listOf(genByte)): bs =>
      Edid.monitorName(bs.toArray)
      true

  property("monitorName never returns a name containing a control character"):
    forAll(Gen.listOf(genByte)): bs =>
      Edid.monitorName(bs.toArray) match
        case None       => true
        case Some(name) => name.forall(c => !(c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F)))

  // ── Gpu.vendorName ──────────────────────────────────────────────────

  test("vendorName: known vendor ids"):
    assertEquals(Gpu.vendorName(0x8086), "Intel")
    assertEquals(Gpu.vendorName(0x1002), "AMD")
    assertEquals(Gpu.vendorName(0x10de), "NVIDIA")
    assertEquals(Gpu.vendorName(0x1af4), "virtio")
    assertEquals(Gpu.vendorName(0x1234), "QEMU")

  test("vendorName: unknown vendor id -> its hex"):
    assertEquals(Gpu.vendorName(0x15ad), "15ad")

  // ── DrmFormat.compact ───────────────────────────────────────────────

  test("compact: eDP-1 1920x1200 for the laptop fixture"):
    assertEquals(DrmFormat.compact(Yoga2Connectors), "eDP-1 1920x1200")

  test("compact: N displays for several connected"):
    val second = Drm.connector("card1", "HDMI-A-1", Some("connected"), Some("enabled"), Some("On"), Some("1024x768"), None)
    assertEquals(DrmFormat.compact(List(EDp1, second)), "2 displays")

  test("compact: empty for none connected"):
    assertEquals(DrmFormat.compact(Disconnected), "")

  property("compact is empty iff no connector is connected"):
    forAll(Gen.listOf(genConnector)): cs =>
      DrmFormat.compact(cs).isEmpty == cs.forall(!_.connected)

  // ── DrmFormat.detailLines ───────────────────────────────────────────

  test("detailLines: eDP-1 line, then the boot-VGA GPU line"):
    val lines = DrmFormat.detailLines(Yoga2Connectors, List(I915))
    assertEquals(lines.head, "eDP-1 1920x1200 ATNA40CT01-0 on")
    assert(lines.contains("card1 Intel 8086:7d55 i915 active"))

  test("detailLines: boot VGA first among several GPUs"):
    val nvidia = Gpu("card2", 0x10de, 0x28e0, Some("nvidia"), bootVga = true, runtime = Some("active"), hwmon = None)
    val intel  = Gpu("card1", 0x8086, 0xa788, Some("i915"), bootVga = false, runtime = Some("active"), hwmon = None)
    val lines  = DrmFormat.detailLines(Nil, List(intel, nvidia))
    assertEquals(lines.head, "card2 NVIDIA 10de:28e0 nvidia active")

  test("detailLines: a hwmon line is appended under a GPU with hwmon set"):
    val withHwmon = I915.copy(hwmon = Some("hwmon4"))
    val lines      = DrmFormat.detailLines(Nil, List(withHwmon))
    val idx        = lines.indexOf("card1 Intel 8086:7d55 i915 active")
    assert(idx >= 0)
    assertEquals(lines(idx + 1), "  hwmon hwmon4")

  test("detailLines: no hwmon -> no hwmon line"):
    val lines = DrmFormat.detailLines(Nil, List(I915))
    assertEquals(lines.exists(_.contains("hwmon")), false)

  property("detailLines and fields are total on arbitrary readings"):
    forAll(Gen.listOf(genConnector), Gen.listOf(genGpu)): (cs, gs) =>
      DrmFormat.detailLines(cs, gs)
      DrmFormat.fields(cs, gs)
      true

  // ── DrmFormat.fields ────────────────────────────────────────────────

  test("fields: count, primary, mode for the laptop fixture"):
    assertEquals(DrmFormat.fields(Yoga2Connectors, List(I915)), Map("count" -> "1", "primary" -> "eDP-1", "mode" -> "1920x1200"))

  test("fields: no connector connected -> count 0, primary and mode empty"):
    assertEquals(DrmFormat.fields(Disconnected, Nil), Map("count" -> "0", "primary" -> "", "mode" -> ""))

  // ── Generators ──────────────────────────────────────────────────────

  private def genConnector: Gen[Connector] =
    for
      card      <- Gen.const("card1")
      name      <- Gen.oneOf("eDP-1", "HDMI-A-1", "DP-1", "DP-2")
      connected <- Gen.oneOf(true, false)
      enabled   <- Gen.oneOf(true, false)
      dpmsOn    <- Gen.option(Gen.oneOf(true, false))
      mode      <- Gen.option(Gen.oneOf("1920x1200", "1024x768"))
      monitor   <- Gen.option(Gen.alphaStr)
    yield Connector(card, name, connected, enabled, dpmsOn, mode, monitor)

  private def genGpu: Gen[Gpu] =
    for
      card    <- Gen.oneOf("card0", "card1")
      vendor  <- Gen.oneOf(0x8086, 0x1002, 0x10de)
      device  <- Gen.choose(0, 0xffff)
      driver  <- Gen.option(Gen.alphaStr)
      bootVga <- Gen.oneOf(true, false)
      runtime <- Gen.option(Gen.oneOf("active", "suspended"))
      hwmon   <- Gen.option(Gen.alphaStr)
    yield Gpu(card, vendor, device, driver, bootVga, runtime, hwmon)
