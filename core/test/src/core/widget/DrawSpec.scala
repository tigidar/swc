package core.widget

import munit.FunSuite
import core.geometry.Size
import core.launcher.LauncherView
import core.panel.{Clock, Edge, PanelState, PanelView}

class DrawSpec extends FunSuite:

  private val white = Colour.argb(0xFFFFFFFFL)

  // The gear is now a bitmap icon, not a `Draw.Text`; the panel
  // draw-command count carries one Draw.Rect per horizontal run of the icon
  // (Icon.draws), computed here rather than hard-coded so it tracks the
  // bitmap in Icons.Gear.
  private val gearRectCount =
    Icon.draws(Icons.Gear, 0, 0, Icon.scaleFor(Icons.Gear, Clock.Font), PanelView.GearFg).length

  test("translate moves every command kind") {
    assertEquals(Draw.Text(1, 2, "a", Style(white)).translate(10, 20), Draw.Text(11, 22, "a", Style(white)))
    assertEquals(Draw.Rect(1, 2, 3, 4, white).translate(1, 1), Draw.Rect(2, 3, 3, 4, white))
    assertEquals(Draw.Glyphs(0, 0, Vector(1), Style(white)).translate(5, 0), Draw.Glyphs(5, 0, Vector(1), Style(white)))
  }

  // The `DrawWire` packing test is gone with the wire; `RasterSpec`
  // replays pixfont's fixtures (the wire's byte lists) through `Raster`.

  // ── The launcher: the pixel layout the C helper used to hard-code ──

  test("launcher draws: background, border, prompt, text, cursor, completion") {
    val ds = LauncherView.draws("fir", "efox", 600, 64)
    val rects = ds.collect { case r: Draw.Rect => (r.x, r.y, r.w, r.h) }
    assertEquals(rects, Vector((0, 0, 600, 64), (0, 0, 600, 2), (0, 62, 600, 2), (0, 0, 2, 64),
      (598, 0, 2, 64), (40 + 3 * 16 + 2, 16 + 4, 2, 24)))
    val texts = ds.collect { case t: Draw.Text => (t.x, t.y, t.s) }
    assertEquals(texts, Vector((16, 16, ">"), (40, 16, "fir"), (40 + 48 + 2 + 4, 16, "efox")))
  }

  test("launcher clips runs one cell short of the right edge and drops the cursor past it") {
    val ds = LauncherView.draws("x" * 50, "", 600, 64)
    val text = ds.collect { case t: Draw.Text if t.x == 40 => t.s }.head
    assertEquals(text.length, (600 - 16 - 40) / 16) // 34: the old C loop's break
    assert(!ds.exists { case r: Draw.Rect => r.w == 2 && r.h == 24; case _ => false })
  }

  test("launcher: a code the font lacks is a blank cell, as the C raster skipped it") {
    val ds = LauncherView.draws("a\tb", "", 600, 64)
    assert(ds.contains(Draw.Text(40, 16, "a b", ds.collect { case t: Draw.Text if t.x == 40 => t.style }.head)))
  }

  // ── strut: the clock is the first panel widget ──

  test("top panel: background, the gear icon, clock at the end centred vertically, accent stripe painted last") {
    val ds = PanelView.draws(Edge.Top, Size(1280, 40), PanelState("12:30"))
    assertEquals(ds.length, 1 + gearRectCount + 1 + 1) // background, the gear, the clock, the stripe
    ds.collectFirst { case t: Draw.Text => t } match
      case Some(t) => assertEquals((t.x, t.y, t.s), (1280 - 80, 4, "12:30"))
      case None    => fail(s"expected the clock text, got $ds")
    assertEquals(ds.last.asInstanceOf[Draw.Rect].y, 38)
  }

  test("left panel: the clock stacks at the end of the long (Y) axis, text horizontal") {
    val placed = PanelView.place(Edge.Left, Size(96, 800), PanelState("01:02"))
    assertEquals(placed.map(_.rect), Vector(core.geometry.Rect(32, 0, 32, 32), core.geometry.Rect(8, 768, 80, 32)))
  }

  // ── Sensor widgets alongside the clock ──

  test("empty sensor fields are omitted — zero width, no draw command") {
    val ds = PanelView.draws(Edge.Top, Size(1280, 40), PanelState("12:30"))
    assertEquals(ds.length, 1 + gearRectCount + 1 + 1)
  }

  test("non-empty sensor fields render, in the default widgets order (memory, temperature, battery, clock) toward the edge") {
    val ds = PanelView.draws(Edge.Top, Size(1280, 40), PanelState("12:30", "55°C", "62%", "87%+"))
    val texts = ds.collect { case t: Draw.Text => t.s }
    assertEquals(texts, Vector("62%  ", "55°C  ", "87%+  ", "12:30"))
  }
