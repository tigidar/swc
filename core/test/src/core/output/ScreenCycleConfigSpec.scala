package core.output

import munit.FunSuite

/** The screen-cycle keys of `/etc/swc/config.json` and the start-up log line. */
class ScreenCycleConfigSpec extends FunSuite:

  test("no keys: default (no start-up cycle, 3 s off), no warnings"):
    assertEquals(ScreenCycleConfig.parse("""{"terminal":"foot"}"""), (ScreenCycleConfig(false, 3L), Nil))

  test("the default off time is 3 s"):
    assertEquals(ScreenCycleConfig.DefaultOffSeconds, 3L)
    assertEquals(ScreenCycleConfig.default, ScreenCycleConfig(startup = false, offSeconds = 3L))

  test("both keys as the generator writes them"):
    assertEquals(
      ScreenCycleConfig.parse("""{"outputs":{},"screenCycleOffSeconds":5,"startupScreenCycle":true}"""),
      (ScreenCycleConfig(true, 5L), Nil))

  test("null keys are not configured"):
    assertEquals(
      ScreenCycleConfig.parse("""{"screenCycleOffSeconds":null,"startupScreenCycle":null}"""),
      (ScreenCycleConfig.default, Nil))

  test("0 s off is allowed"):
    assertEquals(ScreenCycleConfig.parse("""{"screenCycleOffSeconds":0}""")._1.offSeconds, 0L)

  test("wrong types are dropped with one warning each"):
    val (cfg, warnings) = ScreenCycleConfig.parse("""{"screenCycleOffSeconds":-1,"startupScreenCycle":"yes"}""")
    assertEquals(cfg, ScreenCycleConfig.default)
    assertEquals(warnings, List(
      "config: startupScreenCycle \"yes\" is not true|false; ignored",
      "config: screenCycleOffSeconds -1 is not a non-negative integer; ignored"))

  test("fractional seconds are dropped"):
    val (cfg, warnings) = ScreenCycleConfig.parse("""{"screenCycleOffSeconds":1.5}""")
    assertEquals(cfg.offSeconds, 3L)
    assertEquals(warnings.size, 1)

  test("invalid JSON: default and one warning"):
    val (cfg, warnings) = ScreenCycleConfig.parse("{")
    assertEquals(cfg, ScreenCycleConfig.default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.startsWith("config: invalid JSON"))

  test("top level not an object: default and one warning"):
    assertEquals(ScreenCycleConfig.parse("[]"),
      (ScreenCycleConfig.default, List("config: top level is not an object; ignored")))

  test("log line names the output count and the off time in seconds"):
    assertEquals(ScreenCycleConfig.logLine(3, 3000L), "[compositor] screen cycle: off 3 outputs, on in 3 s")
    assertEquals(ScreenCycleConfig.logLine(1, 1500L), "[compositor] screen cycle: off 1 outputs, on in 1.5 s")
    assertEquals(ScreenCycleConfig.logLine(0, 0L), "[compositor] screen cycle: off 0 outputs, on in 0 s")
