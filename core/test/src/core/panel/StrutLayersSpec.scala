package core.panel

import com.github.plokhotnyuk.jsoniter_scala.core.*

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

import core.config.ConfigOverrides.Read
import core.config.JsonOverlay
import core.output.OutputConfig.Json

/** The `strut` sections of `/etc/swc/config.json` < `overrides.json`, and Apply's sparse write. */
class StrutLayersSpec extends ScalaCheckSuite:

  private val System = "/etc/swc/config.json"
  private val Overrides = "/home/u/.config/swc/overrides.json"
  private val Legacy = "/home/u/.config/strut/config.json"

  private def file(path: String, text: String): Read = Read(path, Some(Right(text)))
  private def none(path: String): Read = Read(path, None)
  private def json(text: String): Json = readFromString[Json](text, Json.readerConfig)(using Json.codec)
  private def obj(text: String): Json.Obj = json(text).asInstanceOf[Json.Obj]

  private def load(system: Read, overrides: Read, legacy: Read = none(Legacy)) =
    StrutLayers.load(system, overrides, legacy)

  /** Implemented widget kinds only (the radio/locks defaults warn once written explicitly — WidgetConfigSpec's job). */
  private val widgets: Gen[List[WidgetEntry]] =
    Gen.someOf(WidgetConfig.default.filter(e => WidgetConfig.implementedKinds.contains(e.kind))).map(_.toList)

  private val cfg: Gen[StrutConfig] = for
    edge      <- Gen.oneOf(Edge.values.toSeq)
    thickness <- Gen.choose(1, 96)
    layer     <- Gen.oneOf(PanelLayer.values.toSeq)
    exclusive <- Gen.oneOf(true, false)
    autohide  <- Gen.oneOf(true, false)
    grace     <- Gen.choose(0, 2000)
    strip     <- Gen.choose(1, thickness)
    poll      <- Gen.choose(1, 10000)
    ws        <- widgets
  yield StrutConfig(PanelConfig(edge, thickness, layer, exclusive), autohide = autohide, graceMs = grace,
    stripPx = strip, sensorPollMs = poll, widgets = ws)

  /** A system section: any subset of a generated config's fields. */
  private val systemSection: Gen[Json.Obj] = for
    c    <- cfg
    keys <- Gen.someOf(StrutConfig.fields(c).fields.keys.toList)
  yield Json.Obj(StrutConfig.fields(c).fields.filter((k, _) => keys.contains(k)))

  /** swc's own keys, which strut must keep. */
  private val swcKeys: Gen[Map[String, Json]] =
    Gen.someOf(List(
      "idle" -> json("""{"lockSeconds": 300, "screenOffSeconds": 600}"""),
      "keyboard" -> json("""{"xkb": {"layout": "us", "options": "ctrl:nocaps"}}"""),
      "gamma" -> json("0.9"),
      "outputs" -> json("""{"DP-1": {"scale": 1.5, "mode": "2560x1440@59951"}}""")
    )).map(_.toMap)

  private def render(o: Json): String = writeToString[Json](o)(using Json.codec)

  // ── the overlay (shared with swc) ──────────────────────────────────

  property("deep(d, {}) == d for a strut section"):
    forAll(systemSection)(d => assertEquals(JsonOverlay.deep(d, Json.Obj(Map.empty)), d))

  property("deep(d, u) has every key of u"):
    forAll(systemSection, systemSection) { (d, u) =>
      val Json.Obj(m) = JsonOverlay.deep(d, u): @unchecked
      u.fields.foreach((k, v) => assertEquals(m.get(k), Some(v), k))
    }

  property("parse(render(c)) round-trips"):
    forAll(cfg)(c => assertEquals(StrutConfig.parse(StrutConfig.render(c)), (c, Nil)))

  // ── load ───────────────────────────────────────────────────────────

  test("no files: defaults, no warnings"):
    assertEquals(load(none(System), none(Overrides)), StrutLayers.Loaded(StrutConfig.Default, Nil, Nil))

  test("files without a strut section are not an error"):
    val l = load(file(System, """{"idle": {"lockSeconds": 5}}"""), file(Overrides, """{"gamma": 1}"""))
    assertEquals(l, StrutLayers.Loaded(StrutConfig.Default, Nil, Nil))

  test("an empty overrides file is {}"):
    assertEquals(load(none(System), file(Overrides, " \n")).warnings, Nil)

  test("Default < system < overrides, key by key"):
    val l = load(
      file(System, """{"strut": {"edge": "bottom", "thickness": 40, "autohide": true}}"""),
      file(Overrides, """{"strut": {"thickness": 24}, "gamma": 1}"""))
    assertEquals(l.config.panel.edge, Edge.Bottom)
    assertEquals(l.config.panel.thickness, 24)
    assertEquals(l.config.autohide, true)
    assertEquals(l.config.graceMs, StrutConfig.Default.graceMs)
    assertEquals(l.sources, List(System, Overrides))
    assertEquals(l.warnings, Nil)

  test("widgets replace as a whole list, no element merge"):
    val l = load(
      file(System, """{"strut": {"widgets": [{"kind": "clock"}, {"kind": "cpu"}]}}"""),
      file(Overrides, """{"strut": {"widgets": [{"kind": "memory"}]}}"""))
    assertEquals(l.config.widgets.map(_.kind), List(WidgetKind.Memory))

  test("an invalid file is one warning naming it and is ignored"):
    val l = load(file(System, """{"strut": {"edge": "left"}}"""), file(Overrides, """{"strut": """))
    assertEquals(l.config.panel.edge, Edge.Left)
    assertEquals(l.warnings.size, 1)
    assert(l.warnings.head.startsWith(s"$Overrides: invalid JSON"), l.warnings)

  test("an unreadable file is one warning and is ignored"):
    val l = load(Read(System, Some(Left(s"cannot read $System: denied"))), none(Overrides))
    assertEquals(l.warnings, List(s"cannot read $System: denied; ignored"))

  test("a strut key that is not an object is one warning naming the file"):
    val l = load(none(System), file(Overrides, """{"strut": [1]}"""))
    assertEquals(l.warnings, List(s"$Overrides: strut an array is not an object; ignored"))
    assertEquals(l.config, StrutConfig.Default)

  test("unknown-key and validation warnings name the file the key came from"):
    val l = load(
      file(System, """{"strut": {"thickness": -3, "colour": "red", "edge": "middle"}}"""),
      file(Overrides, """{"strut": {"edge": "nowhere", "sensor_poll_ms": 0}}"""))
    assertEquals(l.warnings.toSet, Set(
      s"$System: thickness -3 is not a positive integer; using default",
      s"$System: unknown key 'colour'",
      s"$Overrides: edge \"nowhere\" is not top|bottom|left|right; using default",
      s"$Overrides: sensor_poll_ms 0 is not a positive integer; using default"))

  // ── migration ──────────────────────────────────────────────────────

  test("no strut section: the legacy file is read, with a deprecation line"):
    val l = load(none(System), file(Overrides, """{"gamma": 1}"""), file(Legacy, """{"edge": "right"}"""))
    assertEquals(l.config.panel.edge, Edge.Right)
    assertEquals(l.sources, List(Legacy))
    assertEquals(l.warnings.size, 1)
    assert(l.warnings.head.startsWith(s"$Legacy is deprecated"), l.warnings)

  test("a strut section, even an empty one, wins over the legacy file"):
    val l = load(none(System), file(Overrides, """{"strut": {}}"""), file(Legacy, """{"edge": "right"}"""))
    assertEquals(l.config, StrutConfig.Default)
    assertEquals(l.warnings, Nil)

  test("legacy warnings name the legacy file"):
    val l = load(none(System), none(Overrides), file(Legacy, """{"bogus": 1}"""))
    assert(l.warnings.contains(s"$Legacy: unknown key 'bogus'"), l.warnings)

  test("--config: one file, its top level the strut object"):
    val l = StrutLayers.loadFile(file("/tmp/c.json", """{"edge": "left", "x": 1}"""))
    assertEquals(l.config.panel.edge, Edge.Left)
    assertEquals(l.warnings, List("/tmp/c.json: unknown key 'x'"))

  // ── Apply ──────────────────────────────────────────────────────────

  test("sparse: only the keys that differ from layers 1 and 2"):
    val declared = StrutLayers.declared(file(System, """{"strut": {"edge": "bottom"}}"""))
    val base = StrutConfig.Default.copy(panel = StrutConfig.Default.panel.copy(edge = Edge.Bottom))
    assertEquals(StrutLayers.sparse(base.copy(autohide = true), declared), obj("""{"autohide": true}"""))
    assertEquals(StrutLayers.sparse(base, declared), Json.Obj(Map.empty))

  test("sparse writes a declared key the draft's other fields would make valid but wrong"):
    // strip_px 40 is invalid under the declared (default) thickness 32, so layers 1+2 give 2;
    // the draft's thickness 64 would make the raw 40 valid on reload unless strip_px is written.
    val declared = obj("""{"strip_px": 40}""")
    val draft = StrutConfig.Default.copy(panel = StrutConfig.Default.panel.copy(thickness = 64))
    assertEquals(StrutLayers.sparse(draft, declared), obj("""{"thickness": 64, "strip_px": 2}"""))

  test("writeOver: no file yet => just the strut section"):
    assertEquals(StrutLayers.writeOver(Overrides, None, obj("""{"edge": "left"}""")).map(json),
      Right(json("""{"strut": {"edge": "left"}}""")))

  test("writeOver refuses to replace a file that is not a JSON object"):
    assert(StrutLayers.writeOver(Overrides, Some("{oops"), Json.Obj(Map.empty)).isLeft)
    assert(StrutLayers.writeOver(Overrides, Some("[1]"), Json.Obj(Map.empty)).isLeft)

  property("writeOver replaces only the strut object and keeps every other key's value"):
    forAll(swcKeys, systemSection, systemSection) { (swc, old, next) =>
      val existing = render(Json.Obj(swc.updated("strut", old)))
      val Json.Obj(out) = json(StrutLayers.writeOver(Overrides, Some(existing), next).toOption.get): @unchecked
      assertEquals(out, swc.updated("strut", next))
    }

  property("Apply then reload equals the draft"):
    forAll(systemSection, swcKeys, Gen.option(systemSection), cfg) { (sys, swc, oldUser, draft) =>
      val system = file(System, render(Json.Obj(Map("strut" -> sys, "idle" -> json("""{"lockSeconds": 9}""")))))
      val existing = render(Json.Obj(oldUser.fold(swc)(u => swc.updated("strut", u))))
      val written = StrutLayers.writeOver(Overrides, Some(existing), StrutLayers.sparse(draft, StrutLayers.declared(system)))
      val reloaded = load(system, file(Overrides, written.toOption.get), file(Legacy, """{"edge": "left"}"""))
      assertEquals(reloaded.config, draft)
      // A generated declared section may itself be invalid (a strip_px over its thickness); the written one never is.
      assert(reloaded.warnings.forall(_.startsWith(s"$System: ")), reloaded.warnings)
    }

  property("Apply writes nothing the declared layers already say"):
    forAll(systemSection) { sys =>
      val system = file(System, render(Json.Obj(Map("strut" -> sys))))
      val declared = StrutLayers.declared(system)
      val base = StrutLayers.merge(List(System -> declared))._1
      assertEquals(StrutLayers.sparse(base, declared), Json.Obj(Map.empty))
    }
