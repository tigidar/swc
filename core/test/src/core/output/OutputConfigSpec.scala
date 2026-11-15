package core.output

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.{Arbitrary, Gen}

import OutputConfig.{Mode, Transform}

class OutputConfigSpec extends ScalaCheckSuite:

  /**
   * Exact output of the real generator (`position` included):
   * `nix build` of `environment.etc."swc/config.json".source` for a minimal
   * NixOS evaluation with `swc.desktop.outputs."DP-1" = { mode =
   * "2560x1440@144"; scale = 1.5; transform = "270"; position = { x = 2160;
   * y = -240; }; }` and `swc.desktop.outputs."HDMI-A-1" = { }` (all defaults).
   */
  private val generated =
    """{
      |  "cursor": {
      |    "size": 24,
      |    "theme": "Adwaita"
      |  },
      |  "gamma": 1.0,
      |  "idle": {
      |    "screenOffTimeoutSec": 420,
      |    "timeoutSeconds": 0
      |  },
      |  "keyboard": {
      |    "repeat": {
      |      "delay": 600,
      |      "rate": 25
      |    },
      |    "xkb": {
      |      "layout": "us",
      |      "options": "",
      |      "variant": ""
      |    }
      |  },
      |  "layout": {
      |    "masterStack": {
      |      "count": 1,
      |      "ratio": 0.55
      |    }
      |  },
      |  "outputs": {
      |    "DP-1": {
      |      "mode": "2560x1440@144",
      |      "position": {
      |        "x": 2160,
      |        "y": -240
      |      },
      |      "scale": 1.5,
      |      "transform": "270"
      |    },
      |    "HDMI-A-1": {
      |      "mode": null,
      |      "position": null,
      |      "scale": 1.0,
      |      "transform": "normal"
      |    }
      |  },
      |  "pointer": {
      |    "accelProfile": "adaptive",
      |    "accelSpeed": 0.0,
      |    "leftHanded": false,
      |    "naturalScroll": false
      |  },
      |  "terminal": "foot",
      |  "touchpad": {
      |    "disableWhileTyping": true,
      |    "naturalScroll": true,
      |    "tapping": true
      |  }
      |}
      |""".stripMargin

  private def outputs(body: String): String = s"""{"outputs":{$body}}"""

  test("the generator's file parses with no warnings"):
    assertEquals(
      OutputConfig.parse(generated),
      (Map("DP-1" -> OutputConfig(
        mode = Some(Mode(2560, 1440, 144000)),
        scale = Some(1.5),
        transform = Some(Transform.Rot270),
        position = Some((2160, -240)),
        mirror = None),
        "HDMI-A-1" -> OutputConfig(
          mode = None,
          scale = Some(1.0),
          transform = Some(Transform.Normal),
          position = None,
          mirror = None)), Nil))

  test("position and mirror"):
    val (cfg, warnings) = OutputConfig.parse(outputs(
      """"HEADLESS-1":{"position":{"x":0,"y":1080},"mirror":null},
        |"HEADLESS-2":{"position":null,"mirror":"HEADLESS-1"}""".stripMargin))
    assertEquals(warnings, Nil)
    assertEquals(cfg("HEADLESS-1").position, Some((0, 1080)))
    assertEquals(cfg("HEADLESS-1").mirror, None)
    assertEquals(cfg("HEADLESS-2"), OutputConfig.empty.copy(mirror = Some("HEADLESS-1")))

  test("fractional refresh is kept in mHz"):
    assertEquals(OutputConfig.parse(outputs(""""eDP-1":{"mode":"1920x1080@59.94"}"""))._1("eDP-1").mode,
      Some(Mode(1920, 1080, 59940)))

  test("empty object: no outputs, no warnings"):
    assertEquals(OutputConfig.parse("{}"), (Map.empty, Nil))

  test("missing outputs key: no outputs, no warnings"):
    assertEquals(OutputConfig.parse("""{"terminal":"foot","gamma":1.0}"""), (Map.empty, Nil))

  test("empty outputs object"):
    assertEquals(OutputConfig.parse(outputs("")), (Map.empty, Nil))

  test("unknown connector fields are ignored"):
    assertEquals(
      OutputConfig.parse(outputs(""""DP-1":{"transform":"90","colour":"blue","extra":{"a":[1,2]}}""")),
      (Map("DP-1" -> OutputConfig.empty.copy(transform = Some(Transform.Rot90))), Nil))

  test("malformed transform: field dropped, warning"):
    val (cfg, warnings) = OutputConfig.parse(outputs(""""DP-1":{"transform":"45","scale":2.0}"""))
    assertEquals(cfg, Map("DP-1" -> OutputConfig.empty.copy(scale = Some(2.0))))
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("DP-1") && warnings.head.contains("transform"), warnings)

  test("transform of the wrong JSON type: field dropped, warning"):
    val (cfg, warnings) = OutputConfig.parse(outputs(""""DP-1":{"transform":90}"""))
    assertEquals(cfg, Map("DP-1" -> OutputConfig.empty))
    assertEquals(warnings.size, 1)

  test("malformed mode: field dropped, warning"):
    for bad <- List("\"1920x1080\"", "\"1920x1080@\"", "\"0x1080@60\"", "\"axb@60\"", "\"1920x1080@1.2.3\"", "60") do
      val (cfg, warnings) = OutputConfig.parse(outputs(s""""DP-1":{"mode":$bad,"transform":"180"}"""))
      assertEquals(cfg, Map("DP-1" -> OutputConfig.empty.copy(transform = Some(Transform.Rot180))), bad)
      assertEquals(warnings.size, 1, bad)
      assert(warnings.head.contains("mode"), warnings)

  test("mirror naming itself: dropped, warning"):
    val (cfg, warnings) = OutputConfig.parse(outputs(""""DP-1":{"mirror":"DP-1"}"""))
    assertEquals(cfg, Map("DP-1" -> OutputConfig.empty))
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("mirror"), warnings)

  test("malformed scale and position: dropped, warning each"):
    val (cfg, warnings) = OutputConfig.parse(outputs(
      """"DP-1":{"scale":0,"position":{"x":1.5,"y":0}},"DP-2":{"scale":"2","position":{"x":0}}"""))
    assertEquals(cfg, Map("DP-1" -> OutputConfig.empty, "DP-2" -> OutputConfig.empty))
    assertEquals(warnings.size, 4)

  test("a connector entry that is not an object: skipped, warning"):
    val (cfg, warnings) = OutputConfig.parse(outputs(""""DP-1":"on","DP-2":{"scale":1.0}"""))
    assertEquals(cfg, Map("DP-2" -> OutputConfig.empty.copy(scale = Some(1.0))))
    assertEquals(warnings.size, 1)

  test("outputs that is not an object: no outputs, warning"):
    assertEquals(OutputConfig.parse("""{"outputs":[]}""")._1, Map.empty)
    assertEquals(OutputConfig.parse("""{"outputs":[]}""")._2.size, 1)

  test("invalid JSON: no outputs, one warning"):
    for bad <- List("", "{", "not json", """{"outputs":{"DP-1":{}}} trailing""", "[1,2]", "[" * 10000) do
      val (cfg, warnings) = OutputConfig.parse(bad)
      assertEquals(cfg, Map.empty, bad)
      assertEquals(warnings.size, 1, bad)

  // ─── properties ────────────────────────────────────────────────────────

  private val genMode: Gen[Mode] =
    for
      w <- Gen.choose(1, 8192)
      h <- Gen.choose(1, 8192)
      r <- Gen.choose(1, 500000)
    yield Mode(w, h, r)

  private val genConnector: Gen[String] =
    Gen.oneOf(Gen.oneOf("eDP-1", "DP-1", "HDMI-A-1", "DVI-I-1", "HEADLESS-2"), Gen.asciiPrintableStr, Gen.alphaNumStr)

  private def genConfig(self: String): Gen[OutputConfig] =
    for
      mode      <- Gen.option(genMode)
      scale     <- Gen.option(Gen.choose(0.01, 8.0))
      transform <- Gen.option(Gen.oneOf(Transform.values.toList))
      position  <- Gen.option(Gen.zip(Arbitrary.arbitrary[Int], Arbitrary.arbitrary[Int]))
      mirror    <- Gen.option(genConnector.suchThat(_ != self))
    yield OutputConfig(mode, scale, transform, position, mirror)

  private val genConfigs: Gen[Map[String, OutputConfig]] =
    Gen.mapOf(genConnector.flatMap(c => genConfig(c).map(c -> _)))

  property("parse(render(cfg)) == cfg, no warnings"):
    forAll(genConfigs) { cfg =>
      assertEquals(OutputConfig.parse(OutputConfig.render(cfg)), (cfg, Nil))
    }

  /**
   * `enum wl_output_transform`, wayland 1.26.0 `wayland-server-protocol.h:5593-5621`
   * (`WL_OUTPUT_TRANSFORM_NORMAL = 0` … `WL_OUTPUT_TRANSFORM_FLIPPED_270 = 7`).
   */
  test("Transform.wlOutputTransform: all eight values match wl_output_transform"):
    val expected = List(
      Transform.Normal     -> 0,
      Transform.Rot90      -> 1,
      Transform.Rot180     -> 2,
      Transform.Rot270     -> 3,
      Transform.Flipped    -> 4,
      Transform.Flipped90  -> 5,
      Transform.Flipped180 -> 6,
      Transform.Flipped270 -> 7
    )
    assertEquals(expected.map(_._1).toSet, Transform.values.toSet)
    expected.foreach { (t, wl) => assertEquals(Transform.wlOutputTransform(t), wl, t.name) }

  property("parse never throws on arbitrary strings"):
    forAll { (s: String) =>
      OutputConfig.parse(s)
      true
    }

  property("parse never throws on JSON-ish fragments"):
    val tokens = Gen.oneOf("{", "}", "[", "]", ",", ":", "\"outputs\"", "\"mode\"", "\"DP-1\"",
      "\"position\"", "\"x\"", "null", "1", "-1e999", "\"90\"", "true", "\"\\u12\"")
    forAll(Gen.listOf(tokens)) { ts =>
      OutputConfig.parse(ts.mkString)
      true
    }
