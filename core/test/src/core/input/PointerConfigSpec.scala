package core.input

import munit.FunSuite

/**
 * `pointer.naturalScroll` / `touchpad.naturalScroll`.
 * `pointer.{accelProfile,accelSpeed,leftHanded}` and
 * `touchpad.{tapping,disableWhileTyping}`.
 */
class PointerConfigSpec extends FunSuite:

  test("no keys: default (mouse off, touchpad on), no warnings"):
    assertEquals(PointerConfig.parse("""{"terminal":"foot"}"""), (PointerConfig(false, true), Nil))
    assertEquals(PointerConfig.default, PointerConfig(mouseNaturalScroll = false, touchpadNaturalScroll = true))
    assertEquals(PointerConfig.default.accelProfile, None)
    assertEquals(PointerConfig.default.accelSpeed, None)
    assertEquals(PointerConfig.default.leftHanded, None)
    assertEquals(PointerConfig.default.tapping, None)
    assertEquals(PointerConfig.default.disableWhileTyping, None)

  test("the generator's sections, as desktop-config.nix writes them"):
    val generated =
      """{"outputs":{},
        | "pointer":{"accelProfile":"adaptive","accelSpeed":0.0,"leftHanded":false,"naturalScroll":false},
        | "touchpad":{"disableWhileTyping":true,"naturalScroll":true,"tapping":true}}""".stripMargin
    assertEquals(PointerConfig.parse(generated), (PointerConfig(
      mouseNaturalScroll = false,
      touchpadNaturalScroll = true,
      accelProfile = Some("adaptive"),
      accelSpeed = Some(0.0),
      leftHanded = Some(false),
      tapping = Some(true),
      disableWhileTyping = Some(true)), Nil))

  test("both flags inverted"):
    assertEquals(
      PointerConfig.parse("""{"pointer":{"naturalScroll":true},"touchpad":{"naturalScroll":false}}"""),
      (PointerConfig(true, false), Nil))

  test("null sections and null keys are not configured"):
    assertEquals(PointerConfig.parse("""{"pointer":null,"touchpad":{"naturalScroll":null}}"""), (PointerConfig.default, Nil))

  test("null section and null keys are not configured"):
    val json = """{"pointer":{"naturalScroll":null,"accelProfile":null,"accelSpeed":null,"leftHanded":null},
                  | "touchpad":null}""".stripMargin
    assertEquals(PointerConfig.parse(json), (PointerConfig.default, Nil))

  test("wrong types are dropped with one warning each"):
    val (cfg, warnings) = PointerConfig.parse("""{"pointer":{"naturalScroll":"yes"},"touchpad":[]}""")
    assertEquals(cfg, PointerConfig.default)
    assertEquals(warnings, List(
      "config: pointer.naturalScroll \"yes\" is not true|false; ignored",
      "config: touchpad an array is not an object; ignored"))

  test("accelProfile: not adaptive|flat is dropped with one warning"):
    val (cfg, warnings) = PointerConfig.parse("""{"pointer":{"accelProfile":"fast"}}""")
    assertEquals(cfg.accelProfile, None)
    assertEquals(warnings, List("config: pointer.accelProfile \"fast\" is not adaptive|flat; ignored"))

  test("accelProfile: wrong type is dropped with one warning"):
    val (cfg, warnings) = PointerConfig.parse("""{"pointer":{"accelProfile":1}}""")
    assertEquals(cfg.accelProfile, None)
    assertEquals(warnings, List("config: pointer.accelProfile 1 is not adaptive|flat; ignored"))

  test("accelSpeed: in range is kept, no warning"):
    assertEquals(PointerConfig.parse("""{"pointer":{"accelSpeed":0.5}}""")._1.accelSpeed, Some(0.5))

  test("accelSpeed: below -1.0 is clamped with one warning"):
    val (cfg, warnings) = PointerConfig.parse("""{"pointer":{"accelSpeed":-2.0}}""")
    assertEquals(cfg.accelSpeed, Some(-1.0))
    assertEquals(warnings, List("config: pointer.accelSpeed -2.0 is below -1.0; clamped to -1.0"))

  test("accelSpeed: above 1.0 is clamped with one warning"):
    val (cfg, warnings) = PointerConfig.parse("""{"pointer":{"accelSpeed":3.0}}""")
    assertEquals(cfg.accelSpeed, Some(1.0))
    assertEquals(warnings, List("config: pointer.accelSpeed 3.0 is above 1.0; clamped to 1.0"))

  test("accelSpeed: wrong type is dropped with one warning"):
    val (cfg, warnings) = PointerConfig.parse("""{"pointer":{"accelSpeed":"fast"}}""")
    assertEquals(cfg.accelSpeed, None)
    assertEquals(warnings, List("config: pointer.accelSpeed \"fast\" is not a number; ignored"))

  test("leftHanded: wrong type is dropped with one warning"):
    val (cfg, warnings) = PointerConfig.parse("""{"pointer":{"leftHanded":"yes"}}""")
    assertEquals(cfg.leftHanded, None)
    assertEquals(warnings, List("config: pointer.leftHanded \"yes\" is not true|false; ignored"))

  test("leftHanded: set"):
    assertEquals(PointerConfig.parse("""{"pointer":{"leftHanded":true}}""")._1.leftHanded, Some(true))

  test("touchpad.tapping: set and wrong type"):
    assertEquals(PointerConfig.parse("""{"touchpad":{"tapping":false}}""")._1.tapping, Some(false))
    val (cfg, warnings) = PointerConfig.parse("""{"touchpad":{"tapping":1}}""")
    assertEquals(cfg.tapping, None)
    assertEquals(warnings, List("config: touchpad.tapping 1 is not true|false; ignored"))

  test("touchpad.disableWhileTyping: set and wrong type"):
    assertEquals(PointerConfig.parse("""{"touchpad":{"disableWhileTyping":false}}""")._1.disableWhileTyping, Some(false))
    val (cfg, warnings) = PointerConfig.parse("""{"touchpad":{"disableWhileTyping":"no"}}""")
    assertEquals(cfg.disableWhileTyping, None)
    assertEquals(warnings, List("config: touchpad.disableWhileTyping \"no\" is not true|false; ignored"))

  test("invalid JSON: default and one warning"):
    val (cfg, warnings) = PointerConfig.parse("""{"pointer":""")
    assertEquals(cfg, PointerConfig.default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.startsWith("config: invalid JSON"), warnings.head)

  test("top level not an object"):
    assertEquals(PointerConfig.parse("[]"), (PointerConfig.default, List("config: top level is not an object; ignored")))

  test("a touchpad takes the touchpad flag, anything else the mouse flag"):
    val c = PointerConfig(mouseNaturalScroll = false, touchpadNaturalScroll = true)
    assertEquals(PointerConfig.naturalScrollFor(touchpad = true, c), true)
    assertEquals(PointerConfig.naturalScrollFor(touchpad = false, c), false)

  test("the start-up log line"):
    assertEquals(
      PointerConfig.logLine(PointerConfig.default),
      "[compositor] config: natural scroll mouse off, touchpad on (applied as pointer devices appear and on reload-config)")

  test("device log line: everything configured and supported"):
    val c = PointerConfig(
      mouseNaturalScroll = false, touchpadNaturalScroll = true,
      accelProfile = Some("flat"), accelSpeed = Some(0.5), leftHanded = Some(true),
      tapping = Some(true), disableWhileTyping = Some(false))
    val supported = PointerConfig.NaturalSupported | PointerConfig.AccelProfileSupported |
      PointerConfig.AccelSpeedSupported | PointerConfig.LeftHandedSupported | PointerConfig.TapSupported |
      PointerConfig.DwtSupported
    assertEquals(
      PointerConfig.deviceLogLine("my-mouse", touchpad = false, natural = false, c, supported),
      "[compositor] pointer my-mouse: touchpad=off natural=off accel=flat/0.5 left_handed=on tap=on dwt=off")

  test("device log line: configured but unsupported fields say unsupported"):
    val c = PointerConfig(
      mouseNaturalScroll = false, touchpadNaturalScroll = true,
      accelProfile = Some("flat"), accelSpeed = Some(0.5), leftHanded = Some(true),
      tapping = Some(true), disableWhileTyping = Some(false))
    assertEquals(
      PointerConfig.deviceLogLine("basic-mouse", touchpad = false, natural = false, c, supported = 0),
      "[compositor] pointer basic-mouse: touchpad=off natural=unsupported accel=unsupported/unsupported " +
        "left_handed=unsupported tap=unsupported dwt=unsupported")

  test("device log line: unconfigured fields say default"):
    assertEquals(
      PointerConfig.deviceLogLine("touchpad0", touchpad = true, natural = true, PointerConfig.default,
        supported = PointerConfig.NaturalSupported),
      "[compositor] pointer touchpad0: touchpad=on natural=on accel=default/default " +
        "left_handed=default tap=default dwt=default")
