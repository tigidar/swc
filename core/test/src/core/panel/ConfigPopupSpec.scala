package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.geometry.{Point, Rect, Size}
import core.widget.{Controls, Draw, TextField, WidgetInput}

/** The configuration popup's state machine, its draw list, the gear target and the evdev key map. */
class ConfigPopupSpec extends ScalaCheckSuite:

  private val cfg: Gen[StrutConfig] = for
    edge      <- Gen.oneOf(Edge.values.toSeq)
    thickness <- Gen.choose(1, 96)
    layer     <- Gen.oneOf(PanelLayer.values.toSeq)
    exclusive <- Gen.oneOf(true, false)
    autohide  <- Gen.oneOf(true, false)
    poll      <- Gen.choose(1, 10000)
  yield StrutConfig(PanelConfig(edge, thickness, layer, exclusive), autohide = autohide,
    stripPx = math.min(2, thickness), sensorPollMs = poll,
    // Implemented kinds only: `radio`/`locks` (design §7's default set) would each add their own
    // "not available" warning once `renderOver` round-trips them through an explicit widgets[]
    // array, which the popup-focused property below does not expect.
    widgets = WidgetConfig.default.filter(e => WidgetConfig.implementedKinds.contains(e.kind)))

  private val input: Gen[WidgetInput] = Gen.oneOf(
    Gen.const(WidgetInput.Up), Gen.const(WidgetInput.Down), Gen.const(WidgetInput.Left), Gen.const(WidgetInput.Right),
    Gen.const(WidgetInput.Submit), Gen.const(WidgetInput.Cancel), Gen.const(WidgetInput.Backspace),
    Gen.const(WidgetInput.Home), Gen.const(WidgetInput.End), Gen.alphaNumChar.map(WidgetInput.Character(_)),
    Gen.oneOf('%', ':', ' ').map(WidgetInput.Character(_))
  )

  private def at(r: ConfigRow, c: StrutConfig = StrutConfig.Default) =
    ConfigPopup.open(c).copy(selected = ConfigPopup.Rows.indexOf(r))

  private def run(s: ConfigPopupState, ins: WidgetInput*): (ConfigPopupState, List[PopupEffect]) =
    ins.foldLeft((s, List.empty[PopupEffect])) { case ((st, fx), in) =>
      val (next, e) = ConfigPopup.handle(st, in)
      (next, fx ++ e)
    }

  private def typed(t: String): Seq[WidgetInput] = t.map(WidgetInput.Character(_))

  // ── Navigation ──────────────────────────────────────────────────────

  property("every input keeps the selection on a row and the draft parseable") {
    forAll(cfg, Gen.listOf(input)) { (c, ins) =>
      val (s, _) = run(ConfigPopup.open(c), ins*)
      val (back, _) = StrutConfig.parse(StrutConfig.render(s.draft))
      s.selected >= 0 && s.selected < ConfigPopup.Rows.length && back == s.draft
    }
  }

  test("Up/Down move the selection and clamp at both ends") {
    val s0 = ConfigPopup.open(StrutConfig.Default)
    assertEquals(run(s0, WidgetInput.Up)._1.selected, 0)
    assertEquals(run(s0, WidgetInput.Down, WidgetInput.Down)._1.selected, 2)
    val last = ConfigPopup.Rows.length - 1
    assertEquals(run(s0, Seq.fill(40)(WidgetInput.Down)*)._1.selected, last)
  }

  test("Escape closes; inside an edit it only cancels the edit") {
    assertEquals(run(ConfigPopup.open(StrutConfig.Default), WidgetInput.Cancel)._2, List(PopupEffect.Close))
    val (s, fx) = run(at(ConfigRow.Thickness), WidgetInput.Submit, WidgetInput.Character('9'), WidgetInput.Cancel)
    assertEquals(fx, Nil)
    assertEquals(s.editing, None)
    assertEquals(s.draft, StrutConfig.Default)
  }

  // ── Choices and toggles ─────────────────────────────────────────────

  property("Return on edge cycles every edge back to the start; Left undoes Right") {
    forAll(cfg) { c =>
      val s = at(ConfigRow.Edge, c)
      val edges = (1 to 4).scanLeft(s)((st, _) => ConfigPopup.activate(st)._1).map(_.draft.panel.edge)
      val rl = run(s, WidgetInput.Right, WidgetInput.Left)._1
      edges.toSet == Edge.values.toSet && edges.last == c.panel.edge && rl.draft == c
    }
  }

  test("toggles flip exclusive and autohide; airplane runs nmcli radio") {
    val (ex, _) = run(at(ConfigRow.Exclusive), WidgetInput.Submit)
    assertEquals(ex.draft.panel.exclusive, !StrutConfig.Default.panel.exclusive)
    val (ah, _) = run(at(ConfigRow.Autohide), WidgetInput.Right)
    assertEquals(ah.draft.autohide, !StrutConfig.Default.autohide)
    val (air, fx) = run(at(ConfigRow.Airplane), WidgetInput.Submit, WidgetInput.Submit)
    assertEquals(air.airplane, false)
    assertEquals(fx, List(PopupEffect.Run(List("nmcli", "radio", "all", "off")), PopupEffect.Run(List("nmcli", "radio", "all", "on"))))
  }

  // ── Text fields ─────────────────────────────────────────────────────

  test("thickness: Return opens the field on the current value, Return commits a valid edit") {
    val (s, _) = run(at(ConfigRow.Thickness), (WidgetInput.Submit +: Seq(WidgetInput.Backspace, WidgetInput.Backspace)) ++
      typed("48") :+ WidgetInput.Submit*)
    assertEquals(s.editing, None)
    assertEquals(s.draft.panel.thickness, 48)
  }

  test("an invalid edit stays open with the reason, the draft untouched") {
    val (s, _) = run(at(ConfigRow.Thickness), (WidgetInput.Submit +: typed("x")) :+ WidgetInput.Submit*)
    assertEquals(s.editing.map(_.buffer), Some("32x"))
    assertEquals(s.message, "thickness must be a positive integer")
    assertEquals(s.draft, StrutConfig.Default)
    val (z, _) = run(at(ConfigRow.SensorPoll), Seq(WidgetInput.Submit, WidgetInput.Home) ++ typed("-") :+ WidgetInput.Submit*)
    assert(z.editing.nonEmpty)
  }

  test("thickness below strip_px pulls strip_px down with it") {
    val c = StrutConfig.Default.copy(stripPx = 8)
    val (s, _) = run(at(ConfigRow.Thickness, c), Seq(WidgetInput.Submit, WidgetInput.Backspace, WidgetInput.Backspace) ++
      typed("4") :+ WidgetInput.Submit*)
    assertEquals((s.draft.panel.thickness, s.draft.stripPx), (4, 4))
  }

  test("clock format: a valid format commits, an unknown directive is refused") {
    val (ok, _) = run(at(ConfigRow.ClockFormat), (WidgetInput.Submit +: typed(":%S")) :+ WidgetInput.Submit*)
    assertEquals(ok.draft.clockFormat.show, StrutConfig.Default.clockFormat.show + ":%S")
    val (bad, _) = run(at(ConfigRow.ClockFormat), (WidgetInput.Submit +: typed("%Q")) :+ WidgetInput.Submit*)
    assert(bad.editing.nonEmpty && bad.message.nonEmpty)
    assertEquals(bad.draft, StrutConfig.Default)
  }

  test("Up/Down inside a field do not move the selection") {
    val (s, _) = run(at(ConfigRow.Thickness), WidgetInput.Submit, WidgetInput.Down, WidgetInput.Up)
    assertEquals(s.selected, ConfigPopup.Rows.indexOf(ConfigRow.Thickness))
    assert(s.editing.nonEmpty)
  }

  // ── Actions ─────────────────────────────────────────────────────────

  property("apply emits the edited copy and nothing else changes it") {
    forAll(cfg, Gen.listOf(input)) { (c, ins) =>
      val (s, _) = run(ConfigPopup.open(c), ins*)
      val (_, fx) = ConfigPopup.activate(s.copy(selected = ConfigPopup.Rows.indexOf(ConfigRow.Apply), editing = None))
      fx == Some(PopupEffect.Apply(s.draft))
    }
  }

  test("connect/forget need an ssid, then run nmcli with it") {
    assertEquals(run(at(ConfigRow.Connect), WidgetInput.Submit)._2, Nil)
    val (withSsid, _) = run(at(ConfigRow.Ssid), (WidgetInput.Submit +: typed("home net")) :+ WidgetInput.Submit*)
    assertEquals(withSsid.ssid, "home net")
    val connect = withSsid.copy(selected = ConfigPopup.Rows.indexOf(ConfigRow.Connect))
    assertEquals(ConfigPopup.activate(connect)._2, Some(PopupEffect.Run(List("nmcli", "device", "wifi", "connect", "home net"))))
    val forget = withSsid.copy(selected = ConfigPopup.Rows.indexOf(ConfigRow.Forget))
    assertEquals(ConfigPopup.activate(forget)._2, Some(PopupEffect.Run(List("nmcli", "connection", "delete", "id", "home net"))))
  }

  // ── Pointer ─────────────────────────────────────────────────────────

  test("a click on a row selects it and acts; padding and the status line do nothing") {
    val s0 = ConfigPopup.open(StrutConfig.Default)
    val y  = ConfigPopup.Pad + ConfigPopup.Rows.indexOf(ConfigRow.Exclusive) * ConfigPopup.Font.h + 3
    val (s, _) = ConfigPopup.click(s0, Point(40, y))
    assertEquals(ConfigPopup.row(s), ConfigRow.Exclusive)
    assertEquals(s.draft.panel.exclusive, false)
    assertEquals(ConfigPopup.click(s0, Point(40, 2)), (s0, None))
    assertEquals(ConfigPopup.rowAt(Point(40, ConfigPopup.Pad + ConfigPopup.Rows.length * ConfigPopup.Font.h)), None)
  }

  property("rowAt is total and agrees with the row rectangles") {
    forAll(Gen.choose(-50, 600), Gen.choose(-50, 600)) { (x, y) =>
      ConfigPopup.rowAt(Point(x, y)) match
        case None    => true
        case Some(i) => i >= 0 && i < ConfigPopup.Rows.length &&
          Rect(0, ConfigPopup.Pad + i * ConfigPopup.Font.h, ConfigPopup.size.w, ConfigPopup.Font.h).contains(Point(x, y))
    }
  }

  // ── Draws ───────────────────────────────────────────────────────────

  property("the draw list is framed in Border, stays inside the fixed size, and has one row of text per row") {
    forAll(cfg, Gen.listOf(input)) { (c, ins) =>
      val (s, _) = run(ConfigPopup.open(c), ins*)
      val ds = ConfigPopup.draws(s)
      val sz = ConfigPopup.size
      val inside = ds.forall {
        case Draw.Rect(x, y, w, h, _) => x >= 0 && y >= 0 && x + w <= sz.w && y + h <= sz.h
        case Draw.Text(x, y, t, _)    => x >= 0 && y >= 0 && x + t.length * ConfigPopup.Font.w <= sz.w && y + ConfigPopup.Font.h <= sz.h
        case _                        => true
      }
      ds.head == Draw.Rect(0, 0, sz.w, sz.h, ConfigPopup.Border) && inside
    }
  }

  test("the editing row draws its text field with a cursor") {
    val (s, _) = run(at(ConfigRow.Thickness), WidgetInput.Submit)
    assert(ConfigPopup.draws(s).exists { case Draw.Rect(_, _, 2, h, _) => h == ConfigPopup.Font.h; case _ => false })
  }

  // ── Apply → panel placement (Panel's arithmetic) ────────────────────

  property("replacement: None iff nothing placement-related changed, else Panel's anchor and zone for the new edge") {
    forAll(cfg, cfg) { (a, b) =>
      val v = PanelVisibility.initial(b.autohide)
      ConfigPopup.replacement(a, b, v) match
        case None => a.panel == b.panel && a.stripPx == b.stripPx && a.autohide == b.autohide
        case Some(p) =>
          p.anchor == Panel.anchorMask(b.panel.edge) &&
          p.exclusive == PanelVisibility.exclusiveZone(v, b.panel) &&
          p.requested == Panel.requestedSize(b.panel.copy(thickness = PanelVisibility.requestedThickness(v, b.panel, b.stripPx))) &&
          p.layer == b.panel.layer
    }
  }

  test("an edge change to bottom moves the anchor and the reserved zone") {
    val (s, _) = run(at(ConfigRow.Edge), WidgetInput.Submit)
    val p = ConfigPopup.replacement(StrutConfig.Default, s.draft, PanelVisibility.Pinned).get
    assertEquals(s.draft.panel.edge, Edge.Bottom)
    assertEquals(p.anchor, Panel.AnchorBottom | Panel.AnchorLeft | Panel.AnchorRight)
    assertEquals(p.exclusive, 32)
    assertEquals(Panel.reservedRect(s.draft.panel, Rect(0, 0, 1920, 1080)), Rect(0, 1048, 1920, 32))
  }

  // ── Persistence ─────────────────────────────────────────────────────

  property("renderOver parses back to the config and keeps keys strut does not model") {
    forAll(cfg) { c =>
      val existing = """{"edge": "left", "future_key": 3}"""
      val out = StrutConfig.renderOver(Some(existing), c)
      val (back, warnings) = StrutConfig.parse(out)
      back == c && warnings == List("unknown key 'future_key'") && out.contains("\"future_key\"")
    }
  }

  test("renderOver replaces an unreadable or non-object file") {
    assertEquals(StrutConfig.renderOver(Some("not json"), StrutConfig.Default), StrutConfig.render(StrutConfig.Default))
    assertEquals(StrutConfig.renderOver(Some("[1]"), StrutConfig.Default), StrutConfig.render(StrutConfig.Default))
    assertEquals(StrutConfig.renderOver(None, StrutConfig.Default), StrutConfig.render(StrutConfig.Default))
  }

  // ── Controls ────────────────────────────────────────────────────────

  property("textField keeps the cursor inside its columns") {
    forAll(Gen.alphaNumStr, Gen.choose(1, 40)) { (t, cols) =>
      val f = TextField.atEnd(t)
      val (sz, ds) = Controls.textField(f, cols, ConfigPopup.Font, core.widget.Style(ConfigPopup.Border), ConfigPopup.Border)
      ds.collect { case Draw.Rect(x, _, _, _, _) => x }.forall(x => x >= 0 && x < sz.w)
    }
  }

  // ── Gear target ─────────────────────────────────────────────────────

  test("the gear is the panel's first target and a click on it toggles the config popup") {
    val buf = Size(1920, 32)
    val ts  = PanelView.targets(Edge.Top, buf, PanelState("12:30"))
    assertEquals(ts.head._1, PanelTarget.Gear)
    val r = ts.head._2
    val s = PointerState(Some(PointerSurface.Panel), Point(r.x + r.w / 2, r.y + r.h / 2))
    assertEquals(PanelPointer.click(s, ts, PointerEvent.Button(PanelPointer.BtnLeft, true)), Some(PanelAction.ToggleConfig))
    assertEquals(PanelTarget.parse("gear"), Some(PanelTarget.Gear))
  }

  test("a press on the config popup is a ConfigClick at the popup-local position") {
    val s = PointerState(Some(PointerSurface.Config), Point(20, 50))
    assertEquals(PanelPointer.click(s, Vector.empty, PointerEvent.Button(PanelPointer.BtnLeft, true)),
      Some(PanelAction.ConfigClick(Point(20, 50))))
  }

  // ── Evdev keys ──────────────────────────────────────────────────────

  test("evdev: navigation keys, shift and caps lock") {
    assertEquals(EvdevKeys.toInput(EvdevKeys.Esc, false), Some(WidgetInput.Cancel))
    assertEquals(EvdevKeys.toInput(EvdevKeys.Enter, false), Some(WidgetInput.Submit))
    assertEquals(EvdevKeys.toInput(EvdevKeys.Down, false), Some(WidgetInput.Down))
    assertEquals(EvdevKeys.toInput(30, false), Some(WidgetInput.Character('a')))
    assertEquals(EvdevKeys.toInput(30, true), Some(WidgetInput.Character('A')))
    assertEquals(EvdevKeys.toInput(30, false, capsLock = true), Some(WidgetInput.Character('A')))
    assertEquals(EvdevKeys.toInput(6, true), Some(WidgetInput.Character('%')))
    assertEquals(EvdevKeys.toInput(42, true), None) // Shift_L itself
  }

  property("evdev: codeFor inverts toInput on every printable ASCII character") {
    forAll(Gen.choose(32, 126).map(_.toChar)) { ch =>
      EvdevKeys.codeFor(ch).exists((code, shift) => EvdevKeys.toInput(code, shift) == Some(WidgetInput.Character(ch)))
    }
  }
