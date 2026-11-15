package core.state

import munit.FunSuite
import kyo.*
import core.geometry.Rect
import core.input.*
import core.layout.{MasterStackLayout, MaximizeLayout}
import core.windows.{Maximize, WindowId}

/**
 * `Super+M` toggles maximize (awesome `c.maximized`),
 * `Super+Ctrl+M` vertical, `Super+Shift+M` horizontal. A maximized window
 * fills the output's usable area (struts excluded) on its axis, is raised
 * above the tiles and leaves the tiling; the same chord again restores the
 * tiling. The client's `set_maximized` / `unset_maximized` take the same
 * path. Chords go through `KeyboardHandler.keyPress` on the translated
 * keysym and on the `rawKeysym` fallback.
 */
class MaximizeChordSpec extends FunSuite with StateHarness:

  private val kid      = KeyboardId("kbd-1")
  private val XKB_m    = 0x006d
  private val XKB_M    = 0x004d
  private val SupCtrl  = Modifiers.Super | Modifiers.Ctrl
  private val SupShift = Modifiers.Super | Modifiers.Shift
  // The fallback case for chords without Shift: the layout translates the
  // key to something unbound (a non-US layout), the raw keysym is `m`.
  private val Unbound  = 0x00b5 // 'µ'

  // A 30 px top bar: the usable area the maximize fills.
  private val usable = Rect(0, 30, 1920, 1050)

  private def key(mods: Modifiers, sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 10, 7L)

  // (chord, mode, translated press, fallback press). With Shift xkb
  // translates to uppercase, so the binding matches through `rawKeysym`.
  private val chords: List[(String, Maximize, InputEvent, InputEvent)] = List(
    ("Super+M",       Maximize.Both,       key(Modifiers.Super, XKB_m, XKB_m), key(Modifiers.Super, Unbound, XKB_m)),
    ("Super+Ctrl+M",  Maximize.Vertical,   key(SupCtrl, XKB_m, XKB_m),         key(SupCtrl, Unbound, XKB_m)),
    ("Super+Shift+M", Maximize.Horizontal, key(SupShift, XKB_m, XKB_m),        key(SupShift, XKB_M, XKB_m)),
  )

  private def mapOn(s: CompositorState, name: String) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(name), None))
    (run(s1)(WindowHandler.mapWindow(id, out1, Some(name), None))._1, id)

  /** Three windows a, b, c with a top strut; c (mapped last) is focused. */
  private def three: (CompositorState, WindowId, WindowId, WindowId) =
    val s = run(stateWithOutput)(InputHandler.handle(InputEvent.UsableAreaChanged(out1, usable)))._1
    val (s0, a) = mapOn(s, "a")
    val (s1, b) = mapOn(s0, "b")
    val (s2, c) = mapOn(s1, "c")
    (s2, a, b, c)

  private def maximized(s: CompositorState, id: WindowId) =
    s.activeWindowList.get(id).flatMap(_.maximized)

  private def tiles(s: CompositorState) =
    MasterStackLayout.arrange(s.activeTilingConfig, s.activeWindowList, s.focused.get.usableArea)

  private def placed(s: CompositorState, floatBase: Map[WindowId, Rect] = Map.empty) =
    MaximizeLayout.arrange(s.activeTilingConfig, s.activeWindowList, s.focused.get.usableArea, floatBase)

  private def withoutKeyboard(e: Chunk[ShellEffect]) =
    e.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard])

  test("dispatch: Super+M / Super+Ctrl+M / Super+Shift+M => ToggleMaximize(Both / Vertical / Horizontal)") {
    chords.foreach { case (_, mode, _, _) =>
      val mods = mode match
        case Maximize.Both       => Modifiers.Super
        case Maximize.Vertical   => SupCtrl
        case Maximize.Horizontal => SupShift
      assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_m), mods, Pressed)), ToggleMaximize(mode): Action)
    }
  }

  test("Maximize.fill: the usable area on the maximized axis, the base on the other") {
    val base = Rect(100, 200, 300, 400)
    assertEquals(Maximize.Both.fill(base, usable), usable)
    assertEquals(Maximize.Vertical.fill(base, usable), Rect(100, 30, 300, 1050))
    assertEquals(Maximize.Horizontal.fill(base, usable), Rect(0, 200, 1920, 400))
  }

  for
    (chord, mode, translated, fallback) <- chords
    (how, press) <- List("translated" -> translated, "rawKeysym fallback" -> fallback)
  do
    test(s"$chord ($how) maximizes the focused window above the tiles; again restores the tiling") {
      val (s0, a, b, c) = three
      val tiled0 = tiles(s0)
      val (s1, e1, _) = run(s0)(InputHandler.handle(press))
      assertEquals(maximized(s1, c), Some(mode))
      assertEquals(s1.activeFocusModel.focused, Some(c))
      assert(e1.contains(ShellEffect.SetMaximized(c, true)), e1)
      assert(e1.contains(ShellEffect.RetileOutput(out1)), e1)
      assert(e1.contains(ShellEffect.RaiseWindow(c)), e1)
      assert(!e1.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e1)
      assert(!e1.contains(ShellEffect.ClearKeyboardFocus), e1)
      assertEquals(tiles(s1).keySet, Set(a, b))
      assertEquals(placed(s1), Map(c -> mode.fill(tiled0(c), usable)))

      val (s2, e2, _) = run(s1)(InputHandler.handle(press))
      assertEquals(maximized(s2, c), None)
      assert(e2.contains(ShellEffect.SetMaximized(c, false)), e2)
      assert(e2.contains(ShellEffect.RetileOutput(out1)), e2)
      assertEquals(tiles(s2), tiled0)
      assertEquals(placed(s2), Map.empty)
      assertEquals(s2.activeFocusModel.focused, Some(c))
    }

  test("Super+M fills exactly the usable area (strut excluded)") {
    val (s0, _, _, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(chords.head._3))
    assertEquals(placed(s1)(c), usable)
  }

  test("another mode replaces the current one; the same mode restores") {
    val (s0, _, _, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(chords(1)._3)) // vertical
    val (s2, _, _) = run(s1)(InputHandler.handle(chords.head._3)) // both
    assertEquals(maximized(s2, c), Some(Maximize.Both))
    val (s3, _, _) = run(s2)(InputHandler.handle(chords.head._3))
    assertEquals(maximized(s3, c), None)
  }

  test("a floating window keeps its recorded geometry on the other axis") {
    val (s0, _, _, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(key(SupCtrl, 0x0020, 0x0020))) // Super+Ctrl+Space: float
    assert(s1.activeWindowList.get(c).exists(_.floating))
    val (s2, _, _) = run(s1)(InputHandler.handle(chords(2)._3)) // horizontal
    val base = Rect(400, 300, 640, 480)
    assertEquals(placed(s2, Map(c -> base)), Map(c -> Rect(0, 300, 1920, 480)))
    val (s3, e3, _) = run(s2)(InputHandler.handle(chords(2)._3))
    assert(e3.contains(ShellEffect.SetMaximized(c, false)), e3)
    assert(s3.activeWindowList.get(c).exists(w => w.floating && w.maximized.isEmpty))
  }

  test("maximizing a fullscreen window leaves fullscreen") {
    val (s0, a, b, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(key(Modifiers.Super, 0x0066, 0x0066))) // Super+F
    assert(s1.activeWindowList.get(c).exists(_.fullscreen))
    val (s2, e2, _) = run(s1)(InputHandler.handle(chords.head._3))
    assert(s2.activeWindowList.get(c).exists(w => !w.fullscreen && w.maximized.contains(Maximize.Both)))
    assert(e2.contains(ShellEffect.UnsetFullscreen(c)), e2)
    assertEquals(placed(s2), Map(c -> usable))
  }

  test("a maximized window stays in the focus cycle") {
    val (s0, a, b, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(chords.head._3))
    val seen = (1 to 4).scanLeft(s1) { (s, _) =>
      run(s)(InputHandler.handle(key(Modifiers.Super, 0x006a, 0x006a)))._1 // Super+J
    }.flatMap(_.activeFocusModel.focused).toSet
    assertEquals(seen, Set(a, b, c))
  }

  test("no focused window: no-op, no focus change") {
    val s = run(stateWithOutput)(InputHandler.handle(InputEvent.UsableAreaChanged(out1, usable)))._1
    chords.foreach { case (chord, _, press, _) =>
      val (s1, e1, _) = run(s)(InputHandler.handle(press))
      assertEquals(s1.outputs, s.outputs, chord)
      assertEquals(withoutKeyboard(e1), Seq.empty, chord)
    }
  }

  test("no output: handled, no effects, state unchanged") {
    List(Modifiers.Super, SupCtrl, SupShift).foreach { mods =>
      val (s1, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_m), mods, Pressed)))
      assert(handled)
      assertEquals(effects.toSeq, Seq.empty)
      assertEquals(s1, CompositorState.empty)
    }
  }

  test("client set_maximized / unset_maximized: same path, even for an unfocused window") {
    val (s0, a, b, c) = three
    val (s1, e1, _) = run(s0)(InputHandler.handle(InputEvent.RequestMaximize(a, true)))
    assertEquals(maximized(s1, a), Some(Maximize.Both))
    assert(e1.contains(ShellEffect.SetMaximized(a, true)), e1)
    assert(e1.contains(ShellEffect.RetileOutput(out1)), e1)
    assertEquals(s1.activeFocusModel.focused, Some(c))
    assertEquals(tiles(s1).keySet, Set(b, c))
    val (s2, e2, _) = run(s1)(InputHandler.handle(InputEvent.RequestMaximize(a, false)))
    assertEquals(maximized(s2, a), None)
    assert(e2.contains(ShellEffect.SetMaximized(a, false)), e2)
    assertEquals(tiles(s2).keySet, Set(a, b, c))
  }

  test("client request that changes nothing still configures") {
    val (s0, _, _, c) = three
    val (s1, e1, _) = run(s0)(InputHandler.handle(InputEvent.RequestMaximize(c, false)))
    assertEquals(maximized(s1, c), None)
    assert(e1.contains(ShellEffect.SetMaximized(c, false)), e1)
  }

  test("client request for an unmapped window: no-op") {
    val (s0, w) = run(stateWithOutput)(WindowHandler.createWindow(Some("w"), None)) match
      case (s, _, id) => (s, id)
    val (s1, e1, _) = run(s0)(InputHandler.handle(InputEvent.RequestMaximize(w, true)))
    assertEquals(s1.outputs, s0.outputs)
    assertEquals(withoutKeyboard(e1), Seq.empty)
  }

  test("help: Super+M, Super+Ctrl+M and Super+Shift+M have entries") {
    List("Super+M", "Super+Ctrl+M", "Super+Shift+M").foreach { chord =>
      assertEquals(KeyBindingMap.default.help.count(_.chord == chord), 1, chord)
    }
  }
