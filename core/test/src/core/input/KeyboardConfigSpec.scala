package core.input

import munit.FunSuite

import core.config.ConfigOverrides
import core.output.ConfigReload

/** `keyboard.xkb` / `keyboard.repeat` of `/etc/swc/config.json`. */
class KeyboardConfigSpec extends FunSuite:

  test("no keys: default (us, no variant, no options, 25/600), no warnings"):
    assertEquals(KeyboardConfig.parse("""{"terminal":"foot"}"""), (KeyboardConfig.default, Nil))
    assertEquals(KeyboardConfig.default, KeyboardConfig("us", "", "", 25, 600))

  test("the generator's section, as desktop-config.nix writes it"):
    val generated =
      """{"keyboard":{"repeat":{"delay":300,"rate":40},
        | "xkb":{"layout":"de","options":"ctrl:nocaps,compose:ralt","variant":"nodeadkeys"}}}""".stripMargin
    assertEquals(KeyboardConfig.parse(generated),
      (KeyboardConfig("de", "nodeadkeys", "ctrl:nocaps,compose:ralt", 40, 300), Nil))

  test("an empty layout is the default; empty variant and options stay empty"):
    assertEquals(
      KeyboardConfig.parse("""{"keyboard":{"xkb":{"layout":"","variant":"","options":""}}}"""),
      (KeyboardConfig.default, Nil))

  test("null sections and null keys are not configured"):
    assertEquals(KeyboardConfig.parse("""{"keyboard":null}"""), (KeyboardConfig.default, Nil))
    assertEquals(
      KeyboardConfig.parse("""{"keyboard":{"xkb":null,"repeat":{"rate":null}}}"""),
      (KeyboardConfig.default, Nil))

  test("repeat rate and delay are clamped with one warning each"):
    val (lo, loW) = KeyboardConfig.parse("""{"keyboard":{"repeat":{"rate":0,"delay":10}}}""")
    assertEquals((lo.repeatRate, lo.repeatDelay), (1, 100))
    assertEquals(loW, List(
      "config: keyboard.repeat.rate 0 is below 1; clamped to 1",
      "config: keyboard.repeat.delay 10 is below 100; clamped to 100"))
    val (hi, hiW) = KeyboardConfig.parse("""{"keyboard":{"repeat":{"rate":1000,"delay":99999999999999999999}}}""")
    assertEquals((hi.repeatRate, hi.repeatDelay), (100, 5000))
    assertEquals(hiW.size, 2)

  test("range edges are accepted without a warning"):
    assertEquals(
      KeyboardConfig.parse("""{"keyboard":{"repeat":{"rate":100,"delay":100}}}"""),
      (KeyboardConfig.default.copy(repeatRate = 100, repeatDelay = 100), Nil))
    assertEquals(
      KeyboardConfig.parse("""{"keyboard":{"repeat":{"rate":1,"delay":5000}}}"""),
      (KeyboardConfig.default.copy(repeatRate = 1, repeatDelay = 5000), Nil))

  test("wrong types are dropped with one warning each"):
    val (cfg, warnings) = KeyboardConfig.parse(
      """{"keyboard":{"xkb":{"layout":7,"variant":[],"options":true},"repeat":{"rate":"fast","delay":2.5}}}""")
    assertEquals(cfg, KeyboardConfig.default)
    assertEquals(warnings, List(
      "config: keyboard.xkb.layout 7 is not a string; ignored",
      "config: keyboard.xkb.variant an array is not a string; ignored",
      "config: keyboard.xkb.options true is not a string; ignored",
      "config: keyboard.repeat.rate \"fast\" is not a whole number; ignored",
      "config: keyboard.repeat.delay 2.5 is not a whole number; ignored"))

  test("non-object sections warn"):
    val (cfg, warnings) = KeyboardConfig.parse("""{"keyboard":{"xkb":"de","repeat":[]}}""")
    assertEquals(cfg, KeyboardConfig.default)
    assertEquals(warnings, List(
      "config: keyboard.xkb \"de\" is not an object; ignored",
      "config: keyboard.repeat an array is not an object; ignored"))
    assertEquals(KeyboardConfig.parse("""{"keyboard":1}""")._2, List("config: keyboard 1 is not an object; ignored"))

  test("a control character in a name is rejected"):
    val (cfg, warnings) = KeyboardConfig.parse("""{"keyboard":{"xkb":{"layout":"de\nus","options":"a\u0000b"}}}""")
    assertEquals(cfg, KeyboardConfig.default)
    assertEquals(warnings, List(
      "config: keyboard.xkb.layout holds a control character; ignored",
      "config: keyboard.xkb.options holds a control character; ignored"))

  test("a name longer than 256 UTF-8 bytes is rejected; 256 is accepted"):
    val ok = "a" * 256
    assertEquals(KeyboardConfig.parse(s"""{"keyboard":{"xkb":{"variant":"$ok"}}}"""),
      (KeyboardConfig.default.copy(variant = ok), Nil))
    // 129 two-byte characters: 129 chars, 258 bytes.
    val long = "é" * 129
    val (cfg, warnings) = KeyboardConfig.parse(s"""{"keyboard":{"xkb":{"layout":"$long"}}}""")
    assertEquals(cfg, KeyboardConfig.default)
    assertEquals(warnings, List("config: keyboard.xkb.layout is 258 bytes, longer than 256; ignored"))

  test("invalid JSON: default and one warning"):
    val (cfg, warnings) = KeyboardConfig.parse("""{"keyboard":""")
    assertEquals(cfg, KeyboardConfig.default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.startsWith("config: invalid JSON"), warnings.head)

  test("top level not an object"):
    assertEquals(KeyboardConfig.parse("[]"), (KeyboardConfig.default, List("config: top level is not an object; ignored")))

  test("log lines"):
    assertEquals(KeyboardConfig.logLine(KeyboardConfig.default), "[compositor] keyboard: xkb us options '' repeat 25/600")
    assertEquals(
      KeyboardConfig.logLine(KeyboardConfig("de", "nodeadkeys", "ctrl:nocaps", 40, 300)),
      "[compositor] keyboard: xkb de(nodeadkeys) options 'ctrl:nocaps' repeat 40/300")
    assertEquals(
      KeyboardConfig.rejectedLine(KeyboardConfig.default.copy(layout = "nonexistent"), "the previous keymap"),
      "[compositor] keyboard: xkb layout 'nonexistent' variant '' rejected; keeping the previous keymap")
    assertEquals(KeyboardConfig.virtualLogLine(KeyboardConfig.default),
      "[compositor] keyboard: virtual, client keymap kept; repeat 25/600")

  test("reload: a keyboard parse warning keeps the running configuration, overrides file named"):
    val sys = ConfigOverrides.Read("/etc/swc/config.json",
      Some(Right("""{"keyboard":{"repeat":{"delay":600,"rate":25},"xkb":{"layout":"de","options":"","variant":""}}}""")))
    val ov  = ConfigOverrides.Read("/o.json", Some(Right("""{"keyboard":{"repeat":{"rate":0}}}""")))
    assertEquals(ConfigReload.parseLayered(sys, ov),
      Left(("/o.json", List("config: keyboard.repeat.rate 0 is below 1; clamped to 1"))))

  test("reload: an unknown layout is not a parse warning (libxkbcommon decides, per keyboard)"):
    val sys = ConfigOverrides.Read("/etc/swc/config.json", Some(Right("""{"keyboard":{"xkb":{"layout":"de"}}}""")))
    val ov  = ConfigOverrides.Read("/o.json", Some(Right("""{"keyboard":{"xkb":{"layout":"nonexistent"}}}""")))
    ConfigReload.parseLayered(sys, ov) match
      case Right((_, json, _)) =>
        assertEquals(KeyboardConfig.parse(json), (KeyboardConfig.default.copy(layout = "nonexistent"), Nil))
      case Left(e) => fail(s"reload refused: $e")
