package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.{Arbitrary, Gen}
import com.github.plokhotnyuk.jsoniter_scala.core.*

import core.output.OutputConfig.Json
import core.plugin.{PluginSpec, PluginTier, Preopen}

class StrutConfigSpec extends ScalaCheckSuite:

  // ── Examples: one valid value per key ────────────────────────────────

  test("edge"):
    assertEquals(StrutConfig.parse("""{"edge":"bottom"}"""),
      (StrutConfig.Default.copy(panel = StrutConfig.Default.panel.copy(edge = Edge.Bottom)), Nil))

  test("thickness"):
    assertEquals(StrutConfig.parse("""{"thickness":40}"""),
      (StrutConfig.Default.copy(panel = StrutConfig.Default.panel.copy(thickness = 40)), Nil))

  test("layer"):
    assertEquals(StrutConfig.parse("""{"layer":"overlay"}"""),
      (StrutConfig.Default.copy(panel = StrutConfig.Default.panel.copy(layer = PanelLayer.Overlay)), Nil))

  test("exclusive"):
    assertEquals(StrutConfig.parse("""{"exclusive":false}"""),
      (StrutConfig.Default.copy(panel = StrutConfig.Default.panel.copy(exclusive = false)), Nil))

  test("autohide"):
    assertEquals(StrutConfig.parse("""{"autohide":true}"""), (StrutConfig.Default.copy(autohide = true), Nil))

  test("grace_ms"):
    assertEquals(StrutConfig.parse("""{"grace_ms":500}"""), (StrutConfig.Default.copy(graceMs = 500), Nil))

  test("strip_px"):
    assertEquals(StrutConfig.parse("""{"thickness":10,"strip_px":5}"""),
      (StrutConfig.Default.copy(panel = StrutConfig.Default.panel.copy(thickness = 10), stripPx = 5), Nil))

  test("clock_format"):
    assertEquals(StrutConfig.parse("""{"clock_format":"%a %H:%M"}"""),
      (StrutConfig.Default.copy(clockFormat = ClockFormat.parse("%a %H:%M").toOption.get), Nil))

  test("bad clock_format: default HH:MM, one warning naming the key"):
    val (cfg, warnings) = StrutConfig.parse("""{"clock_format":"%H:%Q"}""")
    assertEquals(cfg, StrutConfig.Default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.startsWith("clock_format \"%H:%Q\""), warnings)

  test("sensor_poll_ms"):
    assertEquals(StrutConfig.parse("""{"sensor_poll_ms":5000}"""), (StrutConfig.Default.copy(sensorPollMs = 5000), Nil))

  test("bad sensor_poll_ms (zero, negative, wrong type): field dropped, warning"):
    for bad <- List("0", "-1", "\"1000\"", "1.5") do
      val (cfg, warnings) = StrutConfig.parse(s"""{"sensor_poll_ms":$bad}""")
      assertEquals(cfg, StrutConfig.Default, bad)
      assertEquals(warnings.size, 1, bad)
      assert(warnings.head.contains("sensor_poll_ms"), warnings)

  // ── widgets ─────────────────────────────────────────────────────────

  test("widgets: a custom list replaces the default, no merge"):
    val (cfg, warnings) = StrutConfig.parse("""{"widgets":[{"kind":"clock"}]}""")
    assertEquals(cfg, StrutConfig.Default.copy(widgets = List(WidgetEntry(WidgetKind.Clock))))
    assertEquals(warnings, Nil)

  test("widgets absent: the default, not re-validated (same shortcut as plugins' Default.plugins), no warning"):
    val (cfg, warnings) = StrutConfig.parse("{}")
    assertEquals(cfg.widgets, WidgetConfig.default)
    assertEquals(warnings, Nil)

  // ── unknown key ─────────────────────────────────────────────────────

  test("unknown key: one warning, defaults"):
    val (cfg, warnings) = StrutConfig.parse("""{"colour":"blue"}""")
    assertEquals(cfg, StrutConfig.Default)
    assertEquals(warnings, List("unknown key 'colour'"))

  // ── a bad value per key ─────────────────────────────────────────────

  test("bad edge: field dropped, warning"):
    val (cfg, warnings) = StrutConfig.parse("""{"edge":"diagonal"}""")
    assertEquals(cfg, StrutConfig.Default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("edge"), warnings)

  test("bad thickness (zero, negative, wrong type): field dropped, warning"):
    for bad <- List("0", "-5", "\"32\"", "1.5") do
      val (cfg, warnings) = StrutConfig.parse(s"""{"thickness":$bad}""")
      assertEquals(cfg, StrutConfig.Default, bad)
      assertEquals(warnings.size, 1, bad)
      assert(warnings.head.contains("thickness"), warnings)

  test("bad layer: field dropped, warning"):
    val (cfg, warnings) = StrutConfig.parse("""{"layer":"underlay"}""")
    assertEquals(cfg, StrutConfig.Default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("layer"), warnings)

  test("bad exclusive (wrong type): field dropped, warning"):
    val (cfg, warnings) = StrutConfig.parse("""{"exclusive":"maybe"}""")
    assertEquals(cfg, StrutConfig.Default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("exclusive"), warnings)

  test("bad autohide (wrong type): field dropped, warning"):
    val (cfg, warnings) = StrutConfig.parse("""{"autohide":1}""")
    assertEquals(cfg, StrutConfig.Default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("autohide"), warnings)

  test("bad grace_ms (negative): field dropped, warning"):
    val (cfg, warnings) = StrutConfig.parse("""{"grace_ms":-1}""")
    assertEquals(cfg, StrutConfig.Default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("grace_ms"), warnings)

  test("bad strip_px (zero, or above thickness): field dropped, warning"):
    val (cfg1, warnings1) = StrutConfig.parse("""{"strip_px":0}""")
    assertEquals(cfg1, StrutConfig.Default)
    assertEquals(warnings1.size, 1)
    assert(warnings1.head.contains("strip_px"), warnings1)

    val (cfg2, warnings2) = StrutConfig.parse("""{"thickness":10,"strip_px":11}""")
    assertEquals(cfg2, StrutConfig.Default.copy(panel = StrutConfig.Default.panel.copy(thickness = 10)))
    assertEquals(warnings2.size, 1)
    assert(warnings2.head.contains("strip_px"), warnings2)

  // ── invalid JSON / non-object top level ─────────────────────────────

  test("invalid JSON: defaults, one warning"):
    for bad <- List("", "{", "not json", "[1,2]") do
      val (cfg, warnings) = StrutConfig.parse(bad)
      assertEquals(cfg, StrutConfig.Default, bad)
      assertEquals(warnings.size, 1, bad)

  test("non-object top level: defaults, one warning"):
    assertEquals(StrutConfig.parse("42"), (StrutConfig.Default, List("top level is not an object; using defaults")))

  // ── properties ──────────────────────────────────────────────────────

  given Arbitrary[Edge] = Arbitrary(Gen.oneOf(Edge.values.toSeq))
  given Arbitrary[PanelLayer] = Arbitrary(Gen.oneOf(PanelLayer.values.toSeq))
  given Arbitrary[PluginTier] = Arbitrary(Gen.oneOf(PluginTier.values.toSeq))

  private val genPluginName: Gen[String] =
    for
      n     <- Gen.choose(1, 10)
      chars <- Gen.listOfN(n, Gen.oneOf(('a' to 'z') ++ ('0' to '9') :+ '-'))
    yield chars.mkString

  private val genPreopen: Gen[Preopen] = Gen.oneOf("/sys", "/proc/pressure", "/etc/strut").map(p => Preopen(p, p))

  private val genPluginSpec: Gen[PluginSpec] =
    for
      name         <- genPluginName
      path         <- Gen.alphaNumStr.map(s => s"/plugins/${if s.isEmpty then "p" else s}.wasm")
      tier         <- Arbitrary.arbitrary[PluginTier]
      budgetMs     <- Gen.choose(1, 1000)
      recycleAfter <- Gen.choose(0, 10000)
      preopenCount <- if tier == PluginTier.Pure then Gen.const(0) else Gen.choose(0, 2)
      preopen      <- Gen.listOfN(preopenCount, genPreopen)
    yield PluginSpec(name, path, tier, preopen, budgetMs, recycleAfter)

  /** Deduped by name: a generated duplicate would itself trigger a parse warning, breaking the round-trip property below. */
  private val genPlugins: Gen[List[PluginSpec]] =
    for
      n     <- Gen.choose(0, 4)
      specs <- Gen.listOfN(n, genPluginSpec)
    yield specs.foldLeft((Set.empty[String], List.empty[PluginSpec])) { case ((seen, acc), s) =>
      if seen.contains(s.name) then (seen, acc) else (seen + s.name, acc :+ s)
    }._2

  /** Implemented kinds only, each at most once: a not-yet-implemented kind or a duplicate would itself trigger a warning, breaking the round-trip property below (both are WidgetConfigSpec's job). */
  private val genWidgetEntry: Gen[WidgetEntry] =
    for
      kind    <- Gen.oneOf(WidgetConfig.implementedKinds.toSeq)
      enabled <- Gen.oneOf(true, false)
      align   <- Gen.oneOf(Align.Start, Align.Center, Align.End)
    yield WidgetEntry(kind, enabled, align)

  private val genWidgets: Gen[List[WidgetEntry]] =
    for
      n       <- Gen.choose(0, WidgetConfig.implementedKinds.size)
      entries <- Gen.listOfN(n, genWidgetEntry)
    yield entries.foldLeft((Set.empty[WidgetKind], List.empty[WidgetEntry])) { case ((seen, acc), e) =>
      if seen.contains(e.kind) then (seen, acc) else (seen + e.kind, acc :+ e)
    }._2

  /**
   * Thickness is bounded by the default (32): corrupting `thickness` falls
   * back to 32, so `stripPx` (always <= thickness here) stays valid against
   * the fallback too — the one-bad-field property below stays exactly one
   * warning even when the corrupted key is `thickness` itself.
   */
  given Arbitrary[StrutConfig] = Arbitrary(
    for
      edge      <- Arbitrary.arbitrary[Edge]
      thickness <- Gen.choose(1, StrutConfig.Default.panel.thickness)
      layer     <- Arbitrary.arbitrary[PanelLayer]
      exclusive <- Gen.oneOf(true, false)
      autohide  <- Gen.oneOf(true, false)
      graceMs   <- Gen.choose(0, 5000)
      stripPx   <- Gen.choose(1, thickness)
      clock     <- ClockGen.format
      sensorPollMs <- Gen.choose(1, 10000)
      plugins   <- genPlugins
      widgets   <- genWidgets
    yield StrutConfig(PanelConfig(edge, thickness, layer, exclusive), autohide, graceMs, stripPx, clock, sensorPollMs, plugins, widgets)
  )

  property("parse never throws on arbitrary strings"):
    forAll: (s: String) =>
      StrutConfig.parse(s)
      true

  property("parse(render(c)) == (c, Nil) for every generated valid c"):
    forAll: (c: StrutConfig) =>
      StrutConfig.parse(StrutConfig.render(c)) == (c, Nil)

  private val badValues: List[(String, Json)] = List(
    "edge" -> Json.Str("diagonal"),
    "thickness" -> Json.Num(BigDecimal(0)),
    "layer" -> Json.Str("underlay"),
    "exclusive" -> Json.Str("maybe"),
    "autohide" -> Json.Num(BigDecimal(1)),
    "grace_ms" -> Json.Num(BigDecimal(-1)),
    "strip_px" -> Json.Num(BigDecimal(0)),
    "clock_format" -> Json.Str("%H:%Q"),
    "sensor_poll_ms" -> Json.Num(BigDecimal(0))
  )

  property("one bad field yields exactly one warning and leaves the other fields as given"):
    forAll(Arbitrary.arbitrary[StrutConfig], Gen.oneOf(badValues)): (c, kv) =>
      val (key, bad) = kv
      val fields = readFromString[Json](StrutConfig.render(c))(using Json.codec) match
        case Json.Obj(fs) => fs
        case other        => fail(s"render produced a non-object: $other")
      val corrupted = writeToString[Json](Json.Obj(fields.updated(key, bad)))(using Json.codec)
      val (parsed, warnings) = StrutConfig.parse(corrupted)
      val expected = key match
        case "edge"      => c.copy(panel = c.panel.copy(edge = StrutConfig.Default.panel.edge))
        case "thickness" => c.copy(panel = c.panel.copy(thickness = StrutConfig.Default.panel.thickness))
        case "layer"     => c.copy(panel = c.panel.copy(layer = StrutConfig.Default.panel.layer))
        case "exclusive" => c.copy(panel = c.panel.copy(exclusive = StrutConfig.Default.panel.exclusive))
        case "autohide"  => c.copy(autohide = StrutConfig.Default.autohide)
        case "grace_ms"  => c.copy(graceMs = StrutConfig.Default.graceMs)
        case "strip_px"  => c.copy(stripPx = StrutConfig.Default.stripPx)
        case "clock_format" => c.copy(clockFormat = StrutConfig.Default.clockFormat)
        case "sensor_poll_ms" => c.copy(sensorPollMs = StrutConfig.Default.sensorPollMs)
      warnings.size == 1 && parsed == expected

  property("one bad plugins[] entry yields exactly one warning; the other entries survive"):
    forAll(Arbitrary.arbitrary[StrutConfig]): c =>
      val fields = readFromString[Json](StrutConfig.render(c))(using Json.codec) match
        case Json.Obj(fs) => fs
        case other        => fail(s"render produced a non-object: $other")
      val existingPlugins = fields("plugins") match
        case Json.Arr(items) => items
        case other           => fail(s"plugins is not an array: $other")
      val badEntry = Json.Obj(Map("name" -> Json.Str("Bad Name!"), "path" -> Json.Str("/x")))
      val corrupted = writeToString[Json](Json.Obj(fields.updated("plugins", Json.Arr(existingPlugins :+ badEntry))))(using Json.codec)
      val (parsed, warnings) = StrutConfig.parse(corrupted)
      warnings.size == 1 && parsed == c
