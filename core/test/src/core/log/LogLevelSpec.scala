package core.log

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class LogLevelSpec extends ScalaCheckSuite:

  test("each valid WLR_LOG value maps to its level"):
    assertEquals(LogLevel.parse("silent"), LogLevel.Silent)
    assertEquals(LogLevel.parse("error"), LogLevel.Error)
    assertEquals(LogLevel.parse("info"), LogLevel.Info)
    assertEquals(LogLevel.parse("debug"), LogLevel.Debug)

  test("the parse is case-insensitive"):
    assertEquals(LogLevel.parse("DEBUG"), LogLevel.Debug)
    assertEquals(LogLevel.parse("Info"), LogLevel.Info)
    assertEquals(LogLevel.parse("SiLeNt"), LogLevel.Silent)
    assertEquals(LogLevel.parse("ERROR"), LogLevel.Error)

  test("surrounding whitespace is ignored"):
    assertEquals(LogLevel.parse(" debug\n"), LogLevel.Debug)

  test("unset or empty falls back to Error (wlroots' built-in default)"):
    assertEquals(LogLevel.fromEnv(None), LogLevel.Error)
    assertEquals(LogLevel.parse(""), LogLevel.Error)

  test("unknown values fall back to Error"):
    assertEquals(LogLevel.parse("verbose"), LogLevel.Error)
    assertEquals(LogLevel.parse("3"), LogLevel.Error)

  property("any string outside the four names parses to Error"):
    val names = Set("silent", "error", "info", "debug")
    forAll(Gen.asciiPrintableStr.suchThat(s => !names.contains(s.trim.toLowerCase))) { s =>
      assertEquals(LogLevel.parse(s), LogLevel.Error)
    }

  test("wlr ordinals match enum wlr_log_importance"):
    assertEquals(LogLevel.Silent.wlr, 0)
    assertEquals(LogLevel.Error.wlr, 1)
    assertEquals(LogLevel.Info.wlr, 2)
    assertEquals(LogLevel.Debug.wlr, 3)
