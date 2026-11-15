package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class NetBuildSpec extends ScalaCheckSuite:

  test("classify: wireless flag wins"):
    assertEquals(NetBuild.classify("wlan0", wireless = true), IfaceKind.Wireless)
    assertEquals(NetBuild.classify("lo", wireless = true), IfaceKind.Wireless)

  test("classify: lo without a wireless row is Other"):
    assertEquals(NetBuild.classify("lo", wireless = false), IfaceKind.Other)

  test("classify: anything else without a wireless row is Wired"):
    assertEquals(NetBuild.classify("enp0s31f6", wireless = false), IfaceKind.Wired)
    assertEquals(NetBuild.classify("wg0", wireless = false), IfaceKind.Wired)

  property("classify is total on arbitrary interface names"):
    forAll(Gen.asciiStr, Gen.oneOf(true, false)) { (name, wireless) =>
      NetBuild.classify(name, wireless)
      true
    }

  test("build: wireless row supplies signal, ssid passes through, kind is Wireless"):
    val addrs = List(Addr.V4("10.0.0.5"))
    val r = NetBuild.build("wlan0", up = true, addrs, Some(WirelessLine(70, Dbm(-52))), Some("MySSID"))
    assertEquals(r, NetReading("wlan0", IfaceKind.Wireless, up = true, addrs, Some("MySSID"), Some(Dbm(-52))))

  test("build: no wireless row, no ssid, kind is Wired"):
    val addrs = List(Addr.V4("10.0.0.6"))
    val r = NetBuild.build("eth0", up = true, addrs, None, None)
    assertEquals(r, NetReading("eth0", IfaceKind.Wired, up = true, addrs, None, None))

  property("build never faults on arbitrary input"):
    forAll(
      Gen.asciiStr,
      Gen.oneOf(true, false),
      Gen.listOf(Gen.oneOf(Gen.asciiStr.map(Addr.V4(_)), Gen.asciiStr.map(Addr.V6(_)))),
      Gen.option(Gen.asciiStr)
    ) { (iface, up, addrs, ssid) =>
      NetBuild.build(iface, up, addrs, None, ssid)
      NetBuild.build(iface, up, addrs, Some(WirelessLine(0, Dbm(0))), ssid)
      true
    }
