package core.sys.system

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class SystemSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note: the loop host is a desktop; these are a
  // laptop-shaped capture (2026-10-20) of `/etc/os-release`, `/proc/uptime`
  // and a tainted value the ticket names (512 = bit 9, "warning").

  private val OsReleaseText: String =
    """NAME=NixOS
      |ID=nixos
      |VERSION="26.11 (Zokor)"
      |VERSION_CODENAME=zokor
      |VERSION_ID="26.11"
      |PRETTY_NAME="NixOS 26.11 (Zokor)"
      |# a comment, skipped
      |
      |HOME_URL="https://nixos.org/"
      |""".stripMargin

  private val UptimeText = "7533.51 60120.08\n"

  private val Fixture: SystemInfo = SystemInfo(
    hostname       = Some("laptop"),
    kernel         = Some("7.2.9"),
    osType         = Some("Linux"),
    tainted        = Some(512L),
    bootId         = Some("3f6a1c2e-9b7d-4e21-8a3f-0c1d2e3f4a5b"),
    os             = OsRelease.prettyName(OsRelease.parse(OsReleaseText)),
    vendor         = Some("LENOVO"),
    product        = Some("83CV"),
    productVersion = Some("Yoga Slim 7 14IMH9"),
    bios           = Some("N4BET37W"),
    uptimeS        = Uptime.parse(UptimeText)
  )

  // ── Uptime.parse ────────────────────────────────────────────────────

  test("parse: first float of /proc/uptime"):
    assertEquals(Uptime.parse(UptimeText), Some(7533.51))

  test("parse: malformed text -> None"):
    assertEquals(Uptime.parse(""), None)
    assertEquals(Uptime.parse("not a number\n"), None)

  property("parse is total on arbitrary text"):
    forAll(Gen.asciiPrintableStr): text =>
      Uptime.parse(text)
      true

  // ── Uptime.format ───────────────────────────────────────────────────

  test("format: below 1h -> bare minutes"):
    assertEquals(Uptime.format(300.0), "up 5m")
    assertEquals(Uptime.format(0.0), "up 0m")

  test("format: below 1d -> hours + zero-padded minutes, matches the ticket's own example"):
    assertEquals(Uptime.format(7533.51), "up 2h05")

  test("format: at or above 1d -> days + hours, never minutes"):
    assertEquals(Uptime.format(273600.0), "up 3d 4h")

  // Bounded to < 100 d: beyond two-digit days `up Nd Hh` itself grows past
  // 10 code points (`up 100d 19h` = 11) -- a realistic uptime ceiling, not
  // a defect in the three-tier format.
  property("format is ≤ 10 code points for uptimes under 100 days"):
    forAll(Gen.choose(0.0, 100 * 86400.0 - 1)): seconds =>
      Uptime.format(seconds).length <= 10

  property("format's minute count is monotone non-decreasing within the sub-1h tier"):
    forAll(Gen.choose(0.0, 3599.0), Gen.choose(0.0, 3599.0)): (a, b) =>
      val (lo, hi) = if a <= b then (a, b) else (b, a)
      minutesOf(Uptime.format(lo)) <= minutesOf(Uptime.format(hi))

  property("format's day count is monotone non-decreasing above 1d"):
    forAll(Gen.choose(86400.0, 1e7), Gen.choose(86400.0, 1e7)): (a, b) =>
      val (lo, hi) = if a <= b then (a, b) else (b, a)
      daysOf(Uptime.format(lo)) <= daysOf(Uptime.format(hi))

  private def minutesOf(s: String): Int = s.stripPrefix("up ").stripSuffix("m").toInt
  private def daysOf(s: String): Int    = s.stripPrefix("up ").split("d").head.toInt

  // ── OsRelease.parse ─────────────────────────────────────────────────

  test("parse: NixOS fixture"):
    val m = OsRelease.parse(OsReleaseText)
    assertEquals(m.get("NAME"), Some("NixOS"))
    assertEquals(m.get("VERSION"), Some("26.11 (Zokor)"))
    assertEquals(m.get("PRETTY_NAME"), Some("NixOS 26.11 (Zokor)"))
    assertEquals(m.get("ID"), Some("nixos"))

  test("parse: comments and blank lines are skipped"):
    assertEquals(OsRelease.parse("# comment\n\nNAME=X\n"), Map("NAME" -> "X"))

  test("parse: single-quoted value, no escapes"):
    assertEquals(OsRelease.parse("NAME='a \\ b'\n"), Map("NAME" -> "a \\ b"))

  test("parse: double-quoted escapes -- backslash, dollar, double quote, backtick"):
    assertEquals(OsRelease.parse("X=\"a\\\\b\\$c\\\"d\\`e\"\n"), Map("X" -> "a\\b$c\"d`e"))

  test("parse: unknown escape or unterminated quote drops the line"):
    assertEquals(OsRelease.parse("X=\"a\\nb\"\n"), Map.empty)
    assertEquals(OsRelease.parse("X=\"unterminated\n"), Map.empty)

  test("parse: malformed key is dropped"):
    assertEquals(OsRelease.parse("1BAD=x\nOK=y\n"), Map("OK" -> "y"))

  test("prettyName: PRETTY_NAME wins"):
    assertEquals(OsRelease.prettyName(Map("PRETTY_NAME" -> "P", "NAME" -> "N")), Some("P"))

  test("prettyName: falls back to NAME + VERSION"):
    assertEquals(OsRelease.prettyName(Map("NAME" -> "N", "VERSION" -> "V")), Some("N V"))
    assertEquals(OsRelease.prettyName(Map("NAME" -> "N")), Some("N"))
    assertEquals(OsRelease.prettyName(Map.empty), None)

  property("parse is total on arbitrary text"):
    forAll(Gen.asciiPrintableStr): text =>
      OsRelease.parse(text)
      true

  property("quoting round-trip for generated values without newlines"):
    forAll(genKey, genUnquotedValue): (key, value) =>
      val quoted = "\"" + value.flatMap(escapeChar) + "\""
      OsRelease.parse(s"$key=$quoted\n").get(key) == Some(value)

  private def escapeChar(c: Char): String = c match
    case '\\' | '$' | '"' | '`' => s"\\$c"
    case other                  => other.toString

  private def genKey: Gen[String] =
    for
      head <- Gen.alphaUpperChar
      rest <- Gen.listOf(Gen.oneOf(Gen.alphaUpperChar, Gen.numChar, Gen.const('_')))
    yield (head :: rest).mkString

  private def genUnquotedValue: Gen[String] =
    Gen.listOf(Gen.oneOf(Gen.alphaNumChar, Gen.oneOf('\\', '$', '"', '`', ' ', '(', ')', '.'))).map(_.mkString)

  // ── Tainted.flags ───────────────────────────────────────────────────

  test("flags: 512 (bit 9) -> warning, the ticket's own fixture"):
    assertEquals(Tainted.flags(512L), List("warning"))

  test("flags: 0 -> empty"):
    assertEquals(Tainted.flags(0L), Nil)

  test("flags: bit 0 and bit 1 -> proprietary module, forced load"):
    assertEquals(Tainted.flags(3L), List("proprietary module", "forced load"))

  test("flags: an undocumented high bit -> bit N"):
    assertEquals(Tainted.flags(1L << 40), List("bit 40"))

  // ── SystemFormat ────────────────────────────────────────────────────

  test("compact: up 2h05, the ticket's own example"):
    assertEquals(SystemFormat.compact(Fixture), "up 2h05")

  test("compact: empty (zero width) when uptime is absent"):
    assertEquals(SystemFormat.compact(Fixture.copy(uptimeS = None)), "")

  test("detailLines: the fixture's full set, in order"):
    assertEquals(
      SystemFormat.detailLines(Fixture),
      List(
        "host laptop",
        "kernel 7.2.9 Linux",
        "os NixOS 26.11 (Zokor)",
        "model LENOVO Yoga Slim 7 14IMH9",
        "bios N4BET37W",
        "boot 3f6a1c2e-9b7d-4e21-8a3f-0c1d2e3f4a5b",
        "tainted: warning"
      )
    )

  test("detailLines: model falls back to product_name when product_version is absent"):
    val i = Fixture.copy(productVersion = None)
    assert(SystemFormat.detailLines(i).contains("model LENOVO 83CV"))

  test("detailLines: an absent field drops its line, tainted 0 drops the tainted line"):
    val empty = SystemInfo(None, None, None, Some(0L), None, None, None, None, None, None, None)
    assertEquals(SystemFormat.detailLines(empty), Nil)

  test("fields: the config format-string keys"):
    assertEquals(
      SystemFormat.fields(Fixture),
      Map(
        "uptime" -> "up 2h05",
        "host"   -> "laptop",
        "kernel" -> "7.2.9",
        "os"     -> "NixOS 26.11 (Zokor)",
        "model"  -> "LENOVO Yoga Slim 7 14IMH9"
      )
    )

  property("compact is empty iff uptime is absent"):
    forAll(genInfo): i =>
      SystemFormat.compact(i).isEmpty == i.uptimeS.isEmpty

  property("detailLines and fields are total on arbitrary SystemInfo"):
    forAll(genInfo): i =>
      SystemFormat.detailLines(i)
      SystemFormat.fields(i)
      true

  private def genInfo: Gen[SystemInfo] =
    for
      hostname       <- Gen.option(Gen.alphaStr)
      kernel         <- Gen.option(Gen.alphaStr)
      osType         <- Gen.option(Gen.alphaStr)
      tainted        <- Gen.option(Gen.choose(0L, Long.MaxValue))
      bootId         <- Gen.option(Gen.alphaStr)
      os             <- Gen.option(Gen.alphaStr)
      vendor         <- Gen.option(Gen.alphaStr)
      product        <- Gen.option(Gen.alphaStr)
      productVersion <- Gen.option(Gen.alphaStr)
      bios           <- Gen.option(Gen.alphaStr)
      uptimeS        <- Gen.option(Gen.choose(0.0, 1e7))
    yield SystemInfo(hostname, kernel, osType, tainted, bootId, os, vendor, product, productVersion, bios, uptimeS)
