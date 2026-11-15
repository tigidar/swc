package core.windows

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.geometry.Rect
import kyo.*

import core.output.WorkspaceId
import core.state.{CompositorState, ShellEffect, WindowActions, WindowHandler, WorkspaceHandler}
import core.widget.{Colour, Draw}

/** The focus cue table, the `focus` config key, the border's geometry and the focus target. `colour`, `alone`. */
class FocusCueSpec extends ScalaCheckSuite:

  import FocusCue.*

  // ── cue table ───────────────────────────────────────────────────────

  test("cue: every (decorated, focused) combination under auto, and NoCue under off"):
    val auto = Config()
    val table = List(
      (true, true)   -> Cue.NoCue,
      (true, false)  -> Cue.TitleShade(DefaultShade),
      (false, true)  -> Cue.Border(DefaultBorderPx, DefaultBorderColour),
      (false, false) -> Cue.NoCue
    )
    table.foreach { case ((decorated, focused), want) =>
      assertEquals(cue(decorated, focused, auto), want, (decorated, focused))
      assertEquals(cue(decorated, focused, auto.copy(indicator = Indicator.Off)), Cue.NoCue, (decorated, focused))
      assertEquals(cue(decorated, focused, auto, alone = true), Cue.NoCue, (decorated, focused, "alone"))
    }

  test("cue: the border carries the configured colour"):
    val red = Colour.argb(0xff7f1d1dL)
    assertEquals(cue(false, true, Config(colour = red)), Cue.Border(DefaultBorderPx, red))
    assertEquals(cue(false, true, Config(colour = Colour.argb(0xff4c9fd9L))), Cue.Border(DefaultBorderPx, Colour.argb(0xff4c9fd9L)))

  test("cue: shade 0 means no title shade; the border width follows borderPx"):
    assertEquals(cue(true, false, Config(shade = 0)), Cue.NoCue)
    assertEquals(cue(false, true, Config(borderPx = 5)), Cue.Border(5, DefaultBorderColour))
    assertEquals(cue(false, true, Config(borderPx = 99)), Cue.Border(MaxBorderPx, DefaultBorderColour))

  // ── config ──────────────────────────────────────────────────────────

  test("focus: defaults when absent or null; values parsed"):
    assertEquals(parse("{}"), (default, Nil))
    assertEquals(parse("""{"focus": null}"""), (default, Nil))
    assertEquals(parse("""{"focus": {"indicator": "off", "borderPx": 4, "shade": 0}}"""),
      (Config(Indicator.Off, 4, 0), Nil))
    assertEquals(default, Config(Indicator.Auto, 2, DefaultShade, DefaultBorderColour))
    assert(DefaultShade > 0 && DefaultShade <= 50, "the default shade is slight")

  test("focus.colour: #rrggbb in either case, opaque; the default is a dark red, printed back as #7f1d1d"):
    assertEquals(parse("""{"focus": {"colour": "#4C9FD9"}}"""), (Config(colour = Colour.argb(0xff4c9fd9L)), Nil))
    assertEquals(parse("""{"focus": {"colour": "#000000"}}"""), (Config(colour = Colour.argb(0xff000000L)), Nil))
    assertEquals(parse("""{"focus": {"colour": null}}"""), (default, Nil))
    assertEquals(hex(DefaultBorderColour), "#7f1d1d")
    assertEquals(parseColour(hex(DefaultBorderColour)), Some(DefaultBorderColour))
    val v = DefaultBorderColour.value
    assert(((v >>> 16) & 0xff) > ((v >>> 8) & 0xff) * 3 && ((v >>> 16) & 0xff) > (v & 0xff) * 3, "red dominates")
    assert(((v >>> 16) & 0xff) < 0xa0, "dark")
    for bad <- List("\"7f1d1d\"", "\"#7f1d1\"", "\"#7f1d1d1\"", "\"#gg0000\"", "\"red\"", "7") do
      val (c, w) = parse(s"""{"focus": {"colour": $bad}}""")
      assertEquals(c, default, bad)
      assertEquals(w, List(s"config: focus.colour $bad is not #rrggbb; ignored"), bad)
    assert(logLine(default).endsWith(", colour #7f1d1d"), logLine(default))

  test("focus: out-of-range borderPx and shade are clamped with one warning each"):
    val (c, w) = parse("""{"focus": {"borderPx": 0, "shade": 250}}""")
    assertEquals(c, Config(Indicator.Auto, 1, 100))
    assertEquals(w, List("config: focus.borderPx 0 is below 1; clamped to 1", "config: focus.shade 250 is above 100; clamped to 100"))
    val (c2, w2) = parse("""{"focus": {"borderPx": 9, "shade": -1}}""")
    assertEquals(c2, Config(Indicator.Auto, 8, 0))
    assertEquals(w2.size, 2)

  test("focus: wrong types and unknown keys warn and keep the default"):
    val (c, w) = parse("""{"focus": {"indicator": "on", "borderPx": "2", "shade": 1.5, "colour": "red", "glow": true}}""")
    assertEquals(c, default)
    assertEquals(w, List(
      "config: focus.indicator \"on\" is not auto|off; ignored",
      "config: focus.borderPx \"2\" is not an integer in 1..8; ignored",
      "config: focus.shade 1.5 is not an integer in 0..100; ignored",
      "config: focus.colour \"red\" is not #rrggbb; ignored",
      "config: focus.glow is not a focus key; ignored"))
    assertEquals(parse("""{"focus": true}""")._2, List("config: focus true is not an object; ignored"))
    assertEquals(parse("not json")._1, default)
    assertEquals(parse("not json")._2.size, 1)

  // ── shade ───────────────────────────────────────────────────────────

  test("shade: 0 is identity, 100 is black, alpha kept, channels move towards black"):
    val c = Colour.argb(0xff2b303bL)
    assertEquals(shade(c, 0).value, c.value)
    assertEquals(shade(c, 100).value, 0xff000000)
    assertEquals(shade(Colour.argb(0x80ffffffL), 50).value, 0x80808080)
    val s = shade(c, DefaultShade).value
    assert(s != c.value && ((s >>> 16) & 0xff) < 0x2b && ((s >>> 8) & 0xff) < 0x30 && (s & 0xff) < 0x3b)

  test("an unfocused bar draws differently from the focused one, in every command's colour"):
    val focused = Decoration.draws("t [a]", 400)
    val unfocused = Decoration.draws("t [a]", 400, DefaultShade)
    assertEquals(focused.size, unfocused.size)
    def colour(d: Draw): Int = d match
      case Draw.Rect(_, _, _, _, c) => c.value
      case Draw.Text(_, _, _, st)   => st.fg.value
      case Draw.Glyphs(_, _, _, st) => st.fg.value
    focused.zip(unfocused).foreach((a, b) => assertNotEquals(colour(a), colour(b)))
    assertEquals(Decoration.draws("t [a]", 400, 0), focused)

  test("the border and shaded bar colours are none of the colours the headless checks count"):
    val counted = Set(0xff2b303b, 0xffff00ff, 0xff000000, 0xff00ff00, 0xffffffff, 0xff1b5e20, 0xff8b1a1a)
    assert(!counted.contains(DefaultBorderColour.value))
    assert(!counted.contains(shade(Decoration.Background, DefaultShade).value))

  // ── border geometry ─────────────────────────────────────────────────

  private def inBand(x: Int, y: Int, w: Int, h: Int, px: Int): Boolean =
    x < px || x >= w - px || y < px || y >= h - px

  property("borderRects tile the band exactly (pixel check), including windows smaller than twice the border"):
    forAll(Gen.choose(0, 24), Gen.choose(0, 24), Gen.choose(1, 8)) { (w, h, px) =>
      val rs = borderRects(w, h, px)
      val counts = Array.ofDim[Int](math.max(w, 1), math.max(h, 1))
      rs.foreach { r =>
        assert(r.x >= 0 && r.y >= 0 && r.x + r.w <= w && r.y + r.h <= h, (w, h, px, r))
        for x <- r.x until r.x + r.w; y <- r.y until r.y + r.h do counts(x)(y) += 1
      }
      for x <- 0 until w; y <- 0 until h do
        assertEquals(counts(x)(y), if inBand(x, y, w, h, px) then 1 else 0, (w, h, px, x, y))
      assert(rs.size <= 4)
    }

  property("borderRects: for every window size the areas add up to the band, all inside the window"):
    forAll(Gen.choose(Int.MinValue, Int.MaxValue), Gen.choose(Int.MinValue, Int.MaxValue), Gen.choose(1, 8)) { (w0, h0, px) =>
      val w = math.max(0, math.min(w0, MaxSide)).toLong
      val h = math.max(0, math.min(h0, MaxSide)).toLong
      val rs = borderRects(w0, h0, px)
      val area = rs.map(r => r.w.toLong * r.h).sum
      val band = w * h - math.max(0L, w - 2 * px) * math.max(0L, h - 2 * px)
      assertEquals(area, band, (w0, h0, px))
      rs.foreach(r => assert(r.w > 0 && r.h > 0 && r.x >= 0 && r.y >= 0 && r.x + r.w <= w && r.y + r.h <= h, r))
    }

  test("borderRects: a normal window gets top, bottom, left, right; zero-size windows none"):
    assertEquals(borderRects(100, 50, 2), Vector(
      Rect(0, 0, 100, 2), Rect(0, 48, 100, 2), Rect(0, 2, 2, 46), Rect(98, 2, 2, 46)))
    assertEquals(borderRects(0, 50, 2), Vector.empty)
    assertEquals(borderRects(-5, -5, 2), Vector.empty)
    assertEquals(borderRects(1, 1, 2), Vector(Rect(0, 0, 1, 1)))

  // ── focus target ────────────────────────────────────────────────────

  private object H extends core.state.StateHarness:
    def base: CompositorState = stateWithOutput
    def out1Id = out1
    def go[A](s: CompositorState)(p: A < core.state.EventHandler.Effects)(using kyo.Frame) = run(s)(p)

  /** A pipeline's state, and the activated window after its focus effects (the shell's `lastActivatedId`). */
  private def step[A](s: CompositorState, act: Option[WindowId])(p: A < core.state.EventHandler.Effects)(using kyo.Frame)
      : (CompositorState, Option[WindowId], A) =
    val (s1, effects, a) = H.go(s)(p)
    val act1 = effects.toSeq.foldLeft(act) {
      case (_, ShellEffect.SetKeyboardFocus(id)) => Some(id)
      case (_, ShellEffect.ClearKeyboardFocus)   => None
      case (x, _)                                => x
    }
    (s1, act1, a)

  /** The windows that carry the border (none has a swc bar). */
  private def bordered(s: CompositorState, act: Option[WindowId]): Set[WindowId] =
    val f = focused(s, act)
    val lone = alone(s)
    s.outputs.values.flatMap(_.workspaces.values).flatMap(ws => ws.windows.ordered.flatMap(ws.windows.get)).collect {
      case w if borderable(w) && cue(decorated = false, focused = f.contains(w.id), default, lone).isInstanceOf[Cue.Border] => w.id
    }.toSet

  private def mapNew(s: CompositorState, act: Option[WindowId], name: String) =
    val (s1, a1, id) = step(s, act)(WindowHandler.createWindow(Some(name), None))
    val (s2, a2, _) = step(s1, a1)(WindowHandler.mapWindow(id, H.out1Id, Some(name), None))
    (s2, a2, id)

  test("focus changes (map, keyboard cycle, close, workspace switch, lock) leave exactly one bordered window, or none"):
    val (s1, act1, a) = mapNew(H.base, None, "a")
    assertEquals(bordered(s1, act1), Set.empty[WindowId], "one window on screen, no border")
    assertEquals(focused(s1, act1), Some(a))
    val (s2, act2, b) = mapNew(s1, act1, "b")
    assertEquals(bordered(s2, act2), Set(b))
    val (s3, act3, _) = step(s2, act2)(WindowActions.cycleFocus(1))
    assertEquals(bordered(s3, act3).size, 1)
    assertNotEquals(bordered(s3, act3), bordered(s2, act2))
    val gone = bordered(s3, act3).head
    val (s4, act4, _) = step(s3, act3)(WindowHandler.destroyWindow(gone))
    assertEquals(bordered(s4, act4), Set.empty[WindowId], "the survivor is alone, no border")
    assert(focused(s4, act4).exists(_ != gone), "the survivor is focused")
    val (s4b, act4b, c) = mapNew(s4, act4, "c")
    assertEquals(bordered(s4b, act4b), Set(c))
    val (s5, act5, _) = step(s4b, act4b)(WorkspaceHandler.switchWorkspace(WorkspaceId(2)))
    assertEquals(bordered(s5, act5), Set.empty[WindowId], "empty workspace: no border")
    val (s6, act6, _) = step(s5, act5)(WorkspaceHandler.switchWorkspace(WorkspaceId(1)))
    assertEquals(bordered(s6, act6).size, 1)
    assertEquals(bordered(s6.copy(locked = true), act6), Set.empty[WindowId], "locked: no border")
    val (s7, act7, _) = step(s6, act6)(WindowActions.toggleFullscreen)
    assertEquals(bordered(s7, act7), Set.empty[WindowId], "fullscreen: no border")

  test("alone: counts the shown windows of the active workspaces only — a minimized or hidden-workspace window does not compete"):
    assertEquals(visibleCount(H.base), 0)
    assert(!alone(H.base), "no window: not alone (nothing to cue either way)")
    val (s1, act1, a) = mapNew(H.base, None, "a")
    assertEquals(visibleCount(s1), 1)
    assert(alone(s1))
    val (s2, act2, b) = mapNew(s1, act1, "b")
    assertEquals(visibleCount(s2), 2)
    assert(!alone(s2))
    val (s3, _, _) = step(s2, act2)(WindowActions.minimize(a))
    assert(alone(s3), "the other one minimized: alone")
    val (s4, act4, _) = step(s2, act2)(WorkspaceHandler.switchWorkspace(WorkspaceId(2)))
    assertEquals(visibleCount(s4), 0)
    val (s5, _, _) = mapNew(s4, act4, "c")
    assert(alone(s5), "one window on workspace 2, two on the hidden workspace 1: alone")
    assertEquals(cue(decorated = true, focused = false, default, alone(s5)), Cue.NoCue, "a lone bar is never shaded")

  test("focused: a window on a hidden workspace, gone, minimized or unmapped is not focused"):
    val (s1, act1, a) = mapNew(H.base, None, "a")
    assertEquals(focused(s1, act1), Some(a))
    assertEquals(focused(s1, Some(WindowId(999L))), None)
    assertEquals(focused(s1, None), None)
    val (s2, _, _) = step(s1, act1)(WorkspaceHandler.switchWorkspace(WorkspaceId(2)))
    assertEquals(focused(s2, Some(a)), None)
    val (s3, _, _) = step(s1, act1)(WindowActions.minimize(a))
    assertEquals(focused(s3, Some(a)), None)
    val (s4, _, _) = step(s1, act1)(WindowHandler.unmapWindow(a))
    assertEquals(focused(s4, Some(a)), None)

  test("borderable: never on fullscreen or hidden windows"):
    val w = WindowState(WindowId(1L), mapped = true, None, None, Rect(0, 0, 10, 10))
    assert(borderable(w))
    assert(!borderable(w.copy(fullscreen = true)))
    assert(!borderable(w.copy(minimized = true)))
    assert(!borderable(w.copy(mapped = false)))
