package core.sys.netio

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class NetIoSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a desktop, not the laptop — this fixture is synthetic,
  // reproducing the laptop-shaped layout the design doc's S20 row implies
  // (lo, wlp0s20f3 wireless, enp0s20f0u5 USB ethernet), captured as of
  // 2026-10-20. `enp0s20f0u5`'s row has no space before its first number
  // (the abutting-colon case AC (a) calls out).

  private val Yoga2NetDev: String =
    """Inter-|   Receive                                                |  Transmit
      | face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
      |    lo: 1296      16    0    0    0     0          0         0     1296      16    0    0    0     0       0          0
      |wlp0s20f3: 123456789  98765    1    0    0     0          0        12  23456789   45678    0    0    0     0       0          0
      |enp0s20f0u5:5000000    6000    0    0    0     0          0         0   7000000    8000    0    0    0     0       0          0
      |""".stripMargin

  // ── NetDev.parse ────────────────────────────────────────────────────

  test("parse: laptop fixture's 3 rows, iface/rx/tx read by position"):
    val cs = NetDev.parse(Yoga2NetDev)
    assertEquals(cs.map(_.iface), List("lo", "wlp0s20f3", "enp0s20f0u5"))
    val wifi = cs.find(_.iface == "wlp0s20f3").get
    assertEquals(wifi.rxBytes, 123456789L)
    assertEquals(wifi.rxPackets, 98765L)
    assertEquals(wifi.rxErrs, 1L)
    assertEquals(wifi.txBytes, 23456789L)
    assertEquals(wifi.txPackets, 45678L)
    assertEquals(wifi.txErrs, 0L)

  test("parse: an abutting first number (no space after the colon) still parses"):
    val cs = NetDev.parse(Yoga2NetDev)
    val eth = cs.find(_.iface == "enp0s20f0u5").get
    assertEquals(eth.rxBytes, 5000000L)
    assertEquals(eth.txBytes, 7000000L)

  test("parse: a row with fewer than 16 columns after the colon is dropped"):
    val tooShort = "Inter-|\n face |\n  eth0: 1 2 3 4 5 6 7 8 9 10\n"
    assertEquals(NetDev.parse(tooShort), Nil)

  test("parse: a non-numeric column drops the row"):
    val bad = "Inter-|\n face |\n  eth0: 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 oops\n"
    assertEquals(NetDev.parse(bad), Nil)

  test("parse: a blank or header-only text yields Nil"):
    assertEquals(NetDev.parse(""), Nil)
    assertEquals(NetDev.parse("Inter-|\n face |\n"), Nil)

  property("parse is total on arbitrary text"):
    forAll(Gen.asciiPrintableStr): text =>
      NetDev.parse(text)
      true

  // ── NetDev.fromSysfs ────────────────────────────────────────────────

  test("fromSysfs: both files present"):
    val c = NetDev.fromSysfs("wlan0", Some("1000"), Some("2000")).get
    assertEquals(c, IfCounters("wlan0", 1000L, 0L, 2000L, 0L, 0L, 0L))

  test("fromSysfs: one file missing degrades to a 0 byte count on that side"):
    assertEquals(NetDev.fromSysfs("wlan0", Some("1000"), None).get.txBytes, 0L)
    assertEquals(NetDev.fromSysfs("wlan0", None, Some("2000")).get.rxBytes, 0L)

  test("fromSysfs: both missing or unparsable -> None"):
    assertEquals(NetDev.fromSysfs("wlan0", None, None), None)
    assertEquals(NetDev.fromSysfs("wlan0", Some("oops"), None), None)

  // ── NetRate.between ─────────────────────────────────────────────────

  private def counters(iface: String, rxBytes: Long, txBytes: Long) =
    IfCounters(iface, rxBytes, 0L, txBytes, 0L, 0L, 0L)

  test("between: a typical 2 s delta"):
    val a = List(counters("wlp0s20f3", 1000L, 2000L))
    val b = List(counters("wlp0s20f3", 3000L, 2800L))
    val List(r) = NetRate.between(a, b, 2000L): @unchecked
    assertEquals(r.iface, "wlp0s20f3")
    assertEquals(r.rxBps, 1000.0)
    assertEquals(r.txBps, 400.0)

  test("between: a decreasing byte counter omits that interface"):
    val a = List(counters("wlp0s20f3", 1000L, 2000L))
    val b = List(counters("wlp0s20f3", 999L, 2800L)) // rxBytes decreased
    assertEquals(NetRate.between(a, b, 2000L), Nil)

  test("between: an interface in only one sample is omitted"):
    val a = List(counters("wlp0s20f3", 1000L, 2000L))
    val b = List(counters("enp0s20f0u5", 10L, 10L))
    assertEquals(NetRate.between(a, b, 2000L), Nil)

  test("between: dtMs <= 0 -> Nil"):
    val a = List(counters("wlp0s20f3", 1000L, 2000L))
    val b = List(counters("wlp0s20f3", 3000L, 2800L))
    assertEquals(NetRate.between(a, b, 0L), Nil)
    assertEquals(NetRate.between(a, b, -1L), Nil)

  property("rates are never negative"):
    forAll(Gen.listOf(genCounters), Gen.choose(1L, 60000L)): (cs, dtMs) =>
      val rs = NetRate.between(cs, cs.map(bump), dtMs)
      rs.forall(r => r.rxBps >= 0 && r.txBps >= 0)

  // ── NetIoFormat ─────────────────────────────────────────────────────

  test("compact: rx/tx of the chosen interface, binary units"):
    assertEquals(NetIoFormat.compact(Some(IfRate("wlp0s20f3", 1_258_291.0, 30_720.0))), "rx 1.2M tx 30K")

  test("compact: no chosen interface -> empty"):
    assertEquals(NetIoFormat.compact(None), "")

  test("detailLines: lo excluded, sorted by name"):
    val rs = List(IfRate("lo", 999.0, 999.0), IfRate("wlp0s20f3", 1_258_291.0, 30_720.0), IfRate("enp0s20f0u5", 0.0, 0.0))
    assertEquals(
      NetIoFormat.detailLines(rs),
      List("enp0s20f0u5  rx 0/s  tx 0/s", "wlp0s20f3  rx 1.2M/s  tx 30K/s")
    )

  test("fields: rx/tx/iface of the chosen interface"):
    assertEquals(
      NetIoFormat.fields(Some(IfRate("wlp0s20f3", 1_258_291.0, 30_720.0))),
      Map("rx" -> "1.2M", "tx" -> "30K", "iface" -> "wlp0s20f3")
    )

  test("fields: no chosen interface -> all zero, empty iface"):
    assertEquals(NetIoFormat.fields(None), Map("rx" -> "0", "tx" -> "0", "iface" -> ""))

  property("compact, detailLines and fields are total on arbitrary rates"):
    forAll(Gen.listOf(genRate), Gen.option(genRate)): (rs, r) =>
      NetIoFormat.compact(r)
      NetIoFormat.detailLines(rs)
      NetIoFormat.fields(r)
      true

  // ── lo is never shown ───────────────────────────────────────────────

  property("lo never appears in detailLines"):
    forAll(Gen.listOf(genRate)): rs =>
      !NetIoFormat.detailLines(rs).exists(_.startsWith("lo "))

  // ── Generators ──────────────────────────────────────────────────────

  private def bump(c: IfCounters): IfCounters =
    c.copy(rxBytes = c.rxBytes + 1000, txBytes = c.txBytes + 500)

  private def genCounters: Gen[IfCounters] =
    for
      iface   <- Gen.oneOf("wlp0s20f3", "enp0s20f0u5", "lo")
      rxBytes <- Gen.choose(0L, 1_000_000_000L)
      txBytes <- Gen.choose(0L, 1_000_000_000L)
    yield IfCounters(iface, rxBytes, 0L, txBytes, 0L, 0L, 0L)

  private def genRate: Gen[IfRate] =
    for
      iface <- Gen.oneOf("wlp0s20f3", "enp0s20f0u5", "lo")
      rx    <- Gen.choose(0.0, 1_000_000_000.0)
      tx    <- Gen.choose(0.0, 1_000_000_000.0)
    yield IfRate(iface, rx, tx)
