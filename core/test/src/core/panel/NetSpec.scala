package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.{Arbitrary, Gen}

class NetSpec extends ScalaCheckSuite:

  // ── NetParse.wireless ───────────────────────────────────────────────

  /**
   * Header captured 2026-10-20 on a desktop host (`cat /proc/net/wireless`).
   * The desktop has no active Wi-Fi radio, so the two data rows below are
   * representative examples of the kernel's column layout (`wext-proc.c`:
   * `iface: status link. level. noise. nwid crypt frag retry misc beacon`),
   * not a live capture — `wlan0`'s level is already signed dBm, `wlan1`'s
   * is the legacy unsigned 8-bit encoding.
   */
  private val wirelessFixture =
    """Inter-| sta-|   Quality        |   Discarded packets               | Missed | WE
      | face | tus | link level noise |  nwid  crypt   frag  retry   misc | beacon | 22
      | wlan0: 0000   51.  -61.  -256        0      0      0      0      0        0
      | wlan1: 0000   70.  200.  -256        0      0      0      0      0        0
      |garbage
      |""".stripMargin

  test("wireless: two header lines skipped, level normalised, malformed dropped"):
    assertEquals(
      NetParse.wireless(wirelessFixture),
      Map("wlan0" -> WirelessLine(51, Dbm(-61)), "wlan1" -> WirelessLine(70, Dbm(-56))))

  test("wireless: empty input"):
    assertEquals(NetParse.wireless(""), Map.empty)

  // ── NetParse.nmcliWifi / activeSsid ──────────────────────────────────

  /**
   * No Wi-Fi scan result was available on the desktop on 2026-10-20
   * (`LC_ALL=C nmcli -t -f ACTIVE,SSID,SIGNAL dev wifi` returned empty — no
   * AP in range for the radio); this is a representative `nmcli -t` fixture
   * built from `nmcli(1)`'s documented terse-output escaping (`\:`, `\\`),
   * exercising the escaping the production parser must handle.
   */
  private val nmcliFixture =
    """yes:My\:Home\\Net:72
      |no:Neighbor:45
      |""".stripMargin

  test("nmcliWifi: unescapes SSID, activeSsid picks the ACTIVE row"):
    val lines = NetParse.nmcliWifi(nmcliFixture)
    assertEquals(lines, List(WifiLine(true, """My:Home\Net""", 72), WifiLine(false, "Neighbor", 45)))
    assertEquals(NetParse.activeSsid(lines), Some("""My:Home\Net"""))

  test("nmcliWifi: wrong field count or unparseable ACTIVE/SIGNAL dropped"):
    assertEquals(NetParse.nmcliWifi("yes:SSID"), Nil)
    assertEquals(NetParse.nmcliWifi("maybe:SSID:50"), Nil)
    assertEquals(NetParse.nmcliWifi("yes:SSID:fifty"), Nil)

  test("activeSsid: no active row"):
    assertEquals(NetParse.activeSsid(List(WifiLine(false, "SSID", 50))), None)

  // ── NetParse.defaultRouteIface ────────────────────────────────────────

  /** Captured 2026-10-20 on a desktop host (`cat /proc/net/route`); the one default route is `enp109s0`, metric 100. */
  private val routeFixture =
    "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT\n" +
    "enp109s0\t00000000\t0100000A\t0003\t0\t0\t100\t00000000\t0\t0\t0\n" +
    "enp109s0\t0000000A\t00000000\t0001\t0\t0\t100\t0000C0FF\t0\t0\t0\n" +
    "wg0\t0000640A\t00000000\t0001\t0\t0\t0\t00FFFFFF\t0\t0\t0\n"

  test("defaultRouteIface: real /proc/net/route from the desktop"):
    assertEquals(NetParse.defaultRouteIface(routeFixture), Some("enp109s0"))

  test("defaultRouteIface: multiple default routes, lowest metric wins"):
    val text =
      "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT\n" +
      "eth0\t00000000\t0100000A\t0003\t0\t0\t200\t00000000\t0\t0\t0\n" +
      "eth1\t00000000\t0100000A\t0003\t0\t0\t50\t00000000\t0\t0\t0\n"
    assertEquals(NetParse.defaultRouteIface(text), Some("eth1"))

  test("defaultRouteIface: destination not 0 or RTF_UP unset is not a default route"):
    val text =
      "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT\n" +
      "eth0\t00000000\t0100000A\t0002\t0\t0\t0\t00000000\t0\t0\t0\n" +
      "eth1\t0000000A\t00000000\t0001\t0\t0\t0\t0000C0FF\t0\t0\t0\n"
    assertEquals(NetParse.defaultRouteIface(text), None)

  test("defaultRouteIface: no rows, empty, header only, malformed"):
    assertEquals(NetParse.defaultRouteIface(""), None)
    assertEquals(NetParse.defaultRouteIface("just one header line"), None)
    assertEquals(NetParse.defaultRouteIface("Iface\tDestination\n\ttoo\tshort\n"), None)

  // ── NetParse.operUp ─────────────────────────────────────────────────

  test("operUp"):
    assertEquals(NetParse.operUp("up", None), true)
    assertEquals(NetParse.operUp("unknown", Some("1")), true)
    assertEquals(NetParse.operUp("unknown", None), false)
    assertEquals(NetParse.operUp("unknown", Some("0")), false)
    assertEquals(NetParse.operUp("down", Some("1")), false)

  // ── NetChoose.choose ────────────────────────────────────────────────

  test("choose: default route in the list and up wins"):
    assertEquals(
      NetChoose.choose(Some("eth0"), List("lo" -> true, "eth0" -> true, "wlan0" -> false)),
      Some("eth0"))

  test("choose: default route down falls back to the first up non-lo interface"):
    assertEquals(
      NetChoose.choose(Some("eth0"), List("lo" -> true, "eth0" -> false, "wlan0" -> true)),
      Some("wlan0"))

  test("choose: default route not in the list falls back"):
    assertEquals(NetChoose.choose(Some("eth9"), List("lo" -> true, "eth0" -> true)), Some("eth0"))

  test("choose: nothing up"):
    assertEquals(NetChoose.choose(None, List("lo" -> true)), None)
    assertEquals(NetChoose.choose(None, Nil), None)

  // ── NetFormat.compact ───────────────────────────────────────────────

  private val fullReading = NetReading(
    "wlan0", IfaceKind.Wireless, up = true,
    addrs = List(Addr.V4("10.0.0.12")), ssid = Some("MySSID"), signal = Some(Dbm(-52)))

  test("compact: fixed order, single spaces"):
    assertEquals(NetFormat.compact(Some(fullReading), 200), "wlan0 MySSID -52 dBm 10.0.0.12")

  test("compact: no ssid or signal (wired)"):
    val r = NetReading("eth0", IfaceKind.Wired, up = true, addrs = List(Addr.V4("10.0.0.5")), ssid = None, signal = None)
    assertEquals(NetFormat.compact(Some(r), 200), "eth0 10.0.0.5")

  test("compact: falls back to the first V6 address when there is no V4"):
    val r = fullReading.copy(addrs = List(Addr.V6("fe80::1"), Addr.V6("fe80::2")))
    assertEquals(NetFormat.compact(Some(r), 200), "wlan0 MySSID -52 dBm fe80::1")

  test("compact: no link cases"):
    assertEquals(NetFormat.compact(None, 200), "no link")
    assertEquals(NetFormat.compact(Some(fullReading.copy(up = false)), 200), "no link")
    assertEquals(NetFormat.compact(Some(fullReading.copy(addrs = Nil)), 200), "no link")

  test("compact: truncates to maxColumns code points"):
    assertEquals(NetFormat.compact(Some(fullReading), 5), "wlan0")
    assertEquals(NetFormat.compact(Some(fullReading), 0), "")

  // ── properties ──────────────────────────────────────────────────────

  given Arbitrary[IfaceKind] = Arbitrary(Gen.oneOf(IfaceKind.Wired, IfaceKind.Wireless, IfaceKind.Other))

  given Arbitrary[Addr] = Arbitrary(Gen.oneOf(
    Gen.alphaNumStr.map(Addr.V4.apply),
    Gen.alphaNumStr.map(Addr.V6.apply)))

  given Arbitrary[Dbm] = Arbitrary(Gen.choose(-100, 0).map(Dbm.apply))

  given Arbitrary[NetReading] = Arbitrary(
    for
      iface  <- Gen.alphaNumStr
      kind   <- Arbitrary.arbitrary[IfaceKind]
      up     <- Gen.oneOf(true, false)
      addrs  <- Gen.listOf(Arbitrary.arbitrary[Addr])
      ssid   <- Gen.option(Gen.alphaNumStr)
      signal <- Gen.option(Arbitrary.arbitrary[Dbm])
    yield NetReading(iface, kind, up, addrs, ssid, signal))

  property("every parser is total on arbitrary strings (no exception)"):
    forAll: (s: String) =>
      NetParse.wireless(s)
      NetParse.nmcliWifi(s)
      NetParse.defaultRouteIface(s)
      NetParse.operUp(s, Some(s))
      true

  private val escapedChar: Gen[Char] = Gen.frequency(3 -> Gen.alphaNumChar, 1 -> Gen.const(':'), 1 -> Gen.const('\\'))
  private val ssidGen: Gen[String] = Gen.listOf(escapedChar).map(_.mkString)

  private def escapeTerse(s: String): String =
    s.flatMap { case '\\' => "\\\\"; case ':' => "\\:"; case c => c.toString }

  property("nmcliWifi round-trips SSIDs containing : and \\"):
    forAll(ssidGen): ssid =>
      NetParse.nmcliWifi(s"yes:${escapeTerse(ssid)}:50") == List(WifiLine(true, ssid, 50))

  property("compact(_, n).codePointCount <= n for all readings and n in 0..200"):
    forAll(Gen.option(Arbitrary.arbitrary[NetReading]), Gen.choose(0, 200)): (r, n) =>
      val out = NetFormat.compact(r, n)
      out.codePointCount(0, out.length) <= n

  private val ifaceNames  = List("lo", "eth0", "eth1", "wlan0", "wg0")
  private val ifaceNameGen: Gen[String] = Gen.oneOf(ifaceNames)
  // Distinct names (real /proc/net output never repeats an interface) so a
  // `List#toMap` lookup is unambiguous when checking the property below.
  private val ifacesGen: Gen[List[(String, Boolean)]] =
    for
      subset <- Gen.someOf(ifaceNames)
      ups    <- Gen.listOfN(subset.size, Gen.oneOf(true, false))
    yield subset.toList.zip(ups)

  property("choose never returns lo and never an interface that is down"):
    forAll(Gen.option(ifaceNameGen), ifacesGen): (defaultRoute, ifaces) =>
      NetChoose.choose(defaultRoute, ifaces) match
        case Some(name) => name != "lo" && ifaces.toMap.getOrElse(name, false)
        case None       => true
