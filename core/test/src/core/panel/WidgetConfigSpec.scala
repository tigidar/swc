package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.output.OutputConfig.Json

class WidgetConfigSpec extends ScalaCheckSuite:

  private def obj(fields: (String, Json)*): Json = Json.Obj(fields.toMap)

  // ── default set (design §7) ──────────────────────────────────────────

  test("default: workspace (start), then end-aligned cpu memory disk temperature radio network battery locks clock, in that order"):
    assertEquals(WidgetConfig.default.map(e => (WidgetKind.name(e.kind), e.align)), List(
      "workspace" -> Align.Start, "cpu" -> Align.End, "memory" -> Align.End, "disk" -> Align.End,
      "temperature" -> Align.End, "radio" -> Align.End, "network" -> Align.End, "battery" -> Align.End,
      "locks" -> Align.End, "clock" -> Align.End
    ))

  test("default: every entry enabled, no format, no interval override"):
    assert(WidgetConfig.default.forall(e => e.enabled && e.format.isEmpty && e.intervalMs.isEmpty))

  test("default, validated: radio and locks warn not available, the rest pass through unchanged"):
    val (entries, warnings) = WidgetConfig.validate(WidgetConfig.default)
    assertEquals(entries, WidgetConfig.default)
    assertEquals(warnings, List("widget kind radio not available", "widget kind locks not available"))

  // ── validate: duplicate kinds ─────────────────────────────────────────

  test("validate: a duplicate kind collapses to the first, one warning"):
    val a = WidgetEntry(WidgetKind.Cpu, align = Align.Start)
    val b = WidgetEntry(WidgetKind.Cpu, align = Align.End)
    val (entries, warnings) = WidgetConfig.validate(List(a, b))
    assertEquals(entries, List(a))
    assertEquals(warnings, List("widgets: duplicate kind 'cpu', keeping the first"))

  // ── validate: intervalMs clamp ────────────────────────────────────────

  test("validate: intervalMs below the family's minimum is clamped, one warning"):
    val e = WidgetEntry(WidgetKind.Cpu, intervalMs = Some(100))
    val (entries, warnings) = WidgetConfig.validate(List(e))
    assertEquals(entries, List(e.copy(intervalMs = Some(1000))))
    assertEquals(warnings, List("widgets[cpu]: interval_ms 100 is below the minimum 1000ms; clamped"))

  test("validate: intervalMs at or above the minimum passes through, no warning"):
    val e = WidgetEntry(WidgetKind.Cpu, intervalMs = Some(1000))
    assertEquals(WidgetConfig.validate(List(e)), (List(e), Nil))

  test("validate: a kind with no documented minimum is never clamped"):
    val e = WidgetEntry(WidgetKind.Clock, intervalMs = Some(1))
    assertEquals(WidgetConfig.validate(List(e)), (List(e), Nil))

  // ── validate: format placeholders ─────────────────────────────────────

  test("validate: a known format field is silent"):
    val e = WidgetEntry(WidgetKind.Cpu, format = Some("cpu {usage}%"))
    assertEquals(WidgetConfig.validate(List(e)), (List(e), Nil))

  test("validate: an unknown format field warns once and falls back to the default format"):
    val e = WidgetEntry(WidgetKind.Cpu, format = Some("{usage} {bogus}"))
    val (entries, warnings) = WidgetConfig.validate(List(e))
    assertEquals(entries, List(e.copy(format = None)))
    assertEquals(warnings, List("widgets[cpu]: format names unknown field '{bogus}'; using the default format"))

  test("validate: several unknown fields are still one warning"):
    val e = WidgetEntry(WidgetKind.Cpu, format = Some("{a} {b} {a}"))
    val (entries, warnings) = WidgetConfig.validate(List(e))
    assertEquals(entries, List(e.copy(format = None)))
    assertEquals(warnings, List("widgets[cpu]: format names unknown fields '{a}', '{b}'; using the default format"))

  test("validate: a kind with no known fields at all (the pre-existing kinds) falls back on any placeholder"):
    val e = WidgetEntry(WidgetKind.Network, format = Some("{iface}"))
    val (entries, warnings) = WidgetConfig.validate(List(e))
    assertEquals(entries, List(e.copy(format = None)))
    assertEquals(warnings, List("widgets[network]: format names unknown field '{iface}'; using the default format"))

  test("validate: a template of 256 chars passes, 257 falls back with one warning"):
    val ok = WidgetEntry(WidgetKind.Cpu, format = Some("x" * 249 + "{usage}"))
    assertEquals(ok.format.get.length, 256)
    assertEquals(WidgetConfig.validate(List(ok))._2, Nil)
    val long = WidgetEntry(WidgetKind.Cpu, format = Some("{usage}" + "x" * 250))
    val (entries, warnings) = WidgetConfig.validate(List(long))
    assertEquals(entries, List(long.copy(format = None)))
    assertEquals(warnings, List("widgets[cpu]: format is longer than 256 chars; using the default format"))

  test("parse: a non-string format is one warning and the default format, without echoing the value"):
    val (entries, warnings) = WidgetConfig.parse(List(obj("kind" -> Json.Str("cpu"), "format" -> Json.Arr(List(Json.Str("\u001b[2J"))))))
    assertEquals(entries, List(WidgetEntry(WidgetKind.Cpu)))
    assertEquals(warnings, List("widgets[0]: format is not a string; using the default format"))

  // ── validate: availability ─────────────────────────────────────────────

  test("validate: an implemented kind never warns 'not available'"):
    WidgetConfig.implementedKinds.foreach { k =>
      val (_, warnings) = WidgetConfig.validate(List(WidgetEntry(k)))
      assertEquals(warnings, Nil, WidgetKind.name(k))
    }

  test("validate: a not-yet-implemented kind warns only when enabled"):
    val (_, enabledWarnings) = WidgetConfig.validate(List(WidgetEntry(WidgetKind.Hwmon, enabled = true)))
    assertEquals(enabledWarnings, List("widget kind hwmon not available"))
    val (_, disabledWarnings) = WidgetConfig.validate(List(WidgetEntry(WidgetKind.Hwmon, enabled = false)))
    assertEquals(disabledWarnings, Nil)

  // ── parse: JSON decode ─────────────────────────────────────────────────

  test("parse: a minimal entry defaults enabled=true, align=end, no format, no interval"):
    val (entries, warnings) = WidgetConfig.parse(List(obj("kind" -> Json.Str("cpu"))))
    assertEquals(warnings, Nil)
    assertEquals(entries, List(WidgetEntry(WidgetKind.Cpu)))

  test("parse: every field read"):
    val (entries, warnings) = WidgetConfig.parse(List(obj(
      "kind" -> Json.Str("cpu"), "enabled" -> Json.Bool(false), "align" -> Json.Str("start"),
      "format" -> Json.Str("cpu {usage}%"), "interval_ms" -> Json.Num(BigDecimal(5000))
    )))
    assertEquals(warnings, Nil)
    assertEquals(entries, List(WidgetEntry(WidgetKind.Cpu, false, Align.Start, Some("cpu {usage}%"), Some(5000))))

  test("parse: an unknown kind is a warning, not an error — the entry is skipped"):
    val (entries, warnings) = WidgetConfig.parse(List(obj("kind" -> Json.Str("bogus"))))
    assertEquals(entries, Nil)
    assertEquals(warnings, List("widgets[0]: unknown kind 'bogus', skipped"))

  test("parse: a missing kind is a warning, the entry is skipped"):
    val (entries, warnings) = WidgetConfig.parse(List(obj("enabled" -> Json.Bool(true))))
    assertEquals(entries, Nil)
    assert(warnings.exists(_.contains("kind")), warnings)

  test("parse: a bad enabled/align/format/interval_ms falls back to its own default, the entry survives"):
    for (key, bad) <- List("enabled" -> Json.Str("yes"), "align" -> Json.Str("middle"),
                            "format" -> Json.Num(BigDecimal(1)), "interval_ms" -> Json.Str("fast")) do
      val (entries, warnings) = WidgetConfig.parse(List(obj("kind" -> Json.Str("cpu"), key -> bad)))
      assertEquals(entries, List(WidgetEntry(WidgetKind.Cpu)), key)
      assertEquals(warnings.size, 1, key)
      assert(warnings.head.contains(key), warnings)

  test("parse: unknown key in an entry, one warning, entry otherwise parses"):
    val (entries, warnings) = WidgetConfig.parse(List(obj("kind" -> Json.Str("cpu"), "colour" -> Json.Str("blue"))))
    assertEquals(entries, List(WidgetEntry(WidgetKind.Cpu)))
    assertEquals(warnings, List("unknown key 'widgets[0].colour'"))

  test("parse: a non-object entry is dropped, one warning, other entries survive"):
    val (entries, warnings) = WidgetConfig.parse(List(Json.Str("nope"), obj("kind" -> Json.Str("clock"))))
    assertEquals(entries, List(WidgetEntry(WidgetKind.Clock)))
    assertEquals(warnings.size, 1)

  test("render is the inverse of parse for a full entry"):
    val e = WidgetEntry(WidgetKind.CpuFreq, false, Align.Center, Some("{ghz} GHz"), Some(3000))
    val (entries, warnings) = WidgetConfig.parse(List(WidgetConfig.render(e)))
    assertEquals(warnings, Nil)
    assertEquals(entries, List(e))

  // ── Format: minimal {field} substitution ───────────────────────────────

  test("Format.render: a template without braces renders verbatim"):
    assertEquals(Format.render("cpu usage", Map.empty), "cpu usage")

  test("Format.render: a known field substitutes"):
    assertEquals(Format.render("cpu {usage}%", Map("usage" -> "42")), "cpu 42%")

  test("Format.render: an unknown field renders literally"):
    assertEquals(Format.render("{bogus}", Map("usage" -> "42")), "{bogus}")

  test("Format.render: {{ and }} escape literal braces"):
    assertEquals(Format.render("{{usage}} {usage}", Map("usage" -> "42")), "{usage} 42")
    assertEquals(Format.render("}}{{", Map.empty), "}{")

  test("Format.render: lone braces, empty and non-name placeholders stay literal"):
    assertEquals(Format.render("a } b { c {} { usage} {us-age}", Map("usage" -> "42")), "a } b { c {} { usage} {us-age}")
    assertEquals(Format.render("{{usage}", Map("usage" -> "42")), "{usage}")
    assertEquals(Format.render("{", Map.empty), "{")

  test("Format.placeholders: escaped and lone braces name nothing"):
    assertEquals(Format.placeholders("{{a}} {b} { c} {"), List("b"))

  test("Format.sanitise: C0, DEL and C1 control characters are removed"):
    assertEquals(Format.sanitise("a\u0000b\nc\u001b[31md\u007fe\u0085f\u009bg"), "abc[31mdefg")

  test("Format.sanitise: capped at 64 code points, a supplementary code point counts once"):
    assertEquals(Format.sanitise("x" * 100), "x" * 64)
    val emoji = "\uD83D\uDE00"
    assertEquals(Format.sanitise(emoji * 70), emoji * 64)

  test("Format.render: a substituted value is sanitised"):
    assertEquals(Format.render("[{host}]", Map("host" -> ("evil\u001b]0;pwn\u0007" + "h" * 100))), "[" + ("evil]0;pwn" + "h" * 100).take(64) + "]")

  property("Format.render is single pass: a value containing {x} is never re-expanded"):
    val value = Gen.listOf(Gen.oneOf(Gen.const("{x}"), Gen.const("{{"), Gen.const("}}"), Gen.alphaNumStr)).map(_.mkString)
    forAll(value): (v: String) =>
      Format.render("{a}", Map("a" -> v, "x" -> "EXPANDED")) == Format.sanitise(v)

  private val anyTemplate: Gen[String] =
    Gen.choose(0, 4096).flatMap(n => Gen.listOfN(n, Gen.frequency(
      3 -> Gen.oneOf('{', '}', '_', 'a', 'u'), 1 -> Gen.choose(Char.MinValue, Char.MaxValue)
    ))).map(_.mkString)

  property("Format.render and placeholders are total on random strings up to 4 KiB, output no longer than the template without values"):
    forAll(anyTemplate): (t: String) =>
      val out = Format.render(t, Map.empty)
      Format.placeholders(t)
      out.length <= t.length

  property("Format.sanitise: no control characters and at most 64 code points, on any input"):
    forAll(Gen.listOf(Gen.choose(Char.MinValue, Char.MaxValue)).map(_.mkString)): (v: String) =>
      val s = Format.sanitise(v)
      s.codePointCount(0, s.length) <= Format.MaxField &&
        !s.exists(c => c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F))

  test("Format.render: an unmatched trailing { renders literally"):
    assertEquals(Format.render("cpu {usage", Map("usage" -> "42")), "cpu {usage")

  test("Format.placeholders: every {name}, duplicates included, in order"):
    assertEquals(Format.placeholders("{a} x {b} {a}"), List("a", "b", "a"))

  property("Format.render: a template without braces always renders verbatim"):
    forAll(Gen.alphaNumStr): (s: String) =>
      Format.render(s, Map.empty) == s

  // ── slots: disabled absent, enabled kept in order ───────────────────────

  test("slots: disabled entries are absent, enabled kept in order"):
    val entries = List(WidgetEntry(WidgetKind.Cpu, enabled = false), WidgetEntry(WidgetKind.Clock))
    assertEquals(WidgetConfig.slots(entries).length, 1)

  test("slots: one Slot per enabled entry, in [[WidgetConfig.default]]'s own order"):
    assertEquals(WidgetConfig.slots(WidgetConfig.default).length, WidgetConfig.default.length)

  test("slot: a not-yet-implemented kind always renders zero width"):
    val s = WidgetConfig.slot(WidgetEntry(WidgetKind.Hwmon))
    assertEquals(s.widget(PanelState("12:00")), (core.geometry.Size(0, 0), Vector.empty))

  test("slot: an implemented sensor kind with no reading yet renders zero width"):
    val s = WidgetConfig.slot(WidgetEntry(WidgetKind.Cpu))
    assertEquals(s.widget(PanelState("12:00", cpu = "")), (core.geometry.Size(0, 0), Vector.empty))

  test("slot: an implemented sensor kind with a reading renders non-zero width"):
    val s = WidgetConfig.slot(WidgetEntry(WidgetKind.Cpu))
    val (size, draws) = s.widget(PanelState("12:00", cpu = "cpu 42%"))
    assert(size.w > 0)
    assert(draws.nonEmpty)

  // ── Live formats ────────────────────────────────────────────────────────

  private val cpuFields = Map("usage" -> "50", "load1" -> "1.24")
  private val memFields = Map("used" -> "7.0G", "total" -> "16.0G", "pct" -> "44")

  private def textDrawn(e: WidgetEntry, s: PanelState): Vector[String] =
    WidgetConfig.slot(e).widget(s)._2.collect { case core.widget.Draw.Text(_, _, t, _) => t }

  test("default formats: cpu: {usage}% and mem: {used} / {total}"):
    assertEquals(WidgetKind.defaultFormat, Map(WidgetKind.Cpu -> "cpu: {usage}%", WidgetKind.Memory -> "mem: {used} / {total}"))
    WidgetKind.defaultFormat.foreach { (k, f) => assertEquals(WidgetConfig.validate(List(WidgetEntry(k, format = Some(f))))._2, Nil) }

  test("slot: cpu and memory draw their default formats over PanelState.fields"):
    val s = PanelState("12:00", memory = "mem 44%", cpu = "cpu 50%",
      fields = Map(WidgetKind.Cpu -> cpuFields, WidgetKind.Memory -> memFields))
    assertEquals(textDrawn(WidgetEntry(WidgetKind.Cpu), s), Vector("cpu: 50%  "))
    assertEquals(textDrawn(WidgetEntry(WidgetKind.Memory), s), Vector("mem: 7.0G / 16.0G  "))

  test("slot: a configured format overrides the default"):
    val s = PanelState("12:00", cpu = "cpu 50%", fields = Map(WidgetKind.Cpu -> cpuFields))
    assertEquals(textDrawn(WidgetEntry(WidgetKind.Cpu, format = Some("{usage}% ({load1}) {{x}}")), s), Vector("50% (1.24) {x}  "))

  test("slot: a placeholder without a value yet draws the compact text, never a literal {usage}"):
    val s = PanelState("12:00", cpu = "cpu --", fields = Map(WidgetKind.Cpu -> Map("load1" -> "0.10")))
    assertEquals(textDrawn(WidgetEntry(WidgetKind.Cpu), s), Vector("cpu --  "))

  test("slot: no reading yet is still zero width with a format set"):
    val s = PanelState("12:00", fields = Map(WidgetKind.Cpu -> cpuFields))
    assertEquals(WidgetConfig.slot(WidgetEntry(WidgetKind.Cpu)).widget(s), (core.geometry.Size(0, 0), Vector.empty))

  test("slot: a kind without a default format or fields keeps its compact text"):
    val s = PanelState("12:00", disk = "/ 40%")
    assertEquals(textDrawn(WidgetEntry(WidgetKind.Disk), s), Vector("/ 40%  "))

  test("slot: a hostile field value is drawn sanitised and unexpanded, as Draw.Text only"):
    val s = PanelState("12:00", cpu = "cpu 1%", fields = Map(WidgetKind.Cpu -> Map("usage" -> "{load1}\u001b[2J\n")))
    val draws = WidgetConfig.slot(WidgetEntry(WidgetKind.Cpu)).widget(s)._2
    assertEquals(draws.collect { case core.widget.Draw.Text(_, _, t, _) => t }, Vector("cpu: {load1}[2J%  "))
    assert(draws.forall(_.isInstanceOf[core.widget.Draw.Text]), draws)
