package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.layout.MasterStackLayout
import core.windows.{StackLayer, WindowId}

/**
 * `Super+T` toggles keep-on-top of the focused window (awesome
 * `c.ontop`). An on-top window is drawn in a scene layer above normal
 * windows and below fullscreen ones; focus and tiling do not change. The
 * chord goes through `KeyboardHandler.keyPress` on the translated keysym
 * and on the `rawKeysym` fallback.
 */
class OnTopChordSpec extends FunSuite with StateHarness:

  private val kid     = KeyboardId("kbd-1")
  private val XKB_t   = 0x0074
  // The fallback case: the layout translates the key to something unbound
  // (a non-US layout), the raw keysym is `t`.
  private val Unbound = 0x00fe // 'þ'

  private def key(mods: Modifiers, sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 10, 7L)

  private val translated = key(Modifiers.Super, XKB_t, XKB_t)
  private val fallback   = key(Modifiers.Super, Unbound, XKB_t)
  private val superF     = key(Modifiers.Super, 0x0066, 0x0066)

  private def mapOn(s: CompositorState, name: String) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(name), None))
    (run(s1)(WindowHandler.mapWindow(id, out1, Some(name), None))._1, id)

  /** Three windows a, b, c; c (mapped last) is focused. */
  private def three: (CompositorState, WindowId, WindowId, WindowId) =
    val (s0, a) = mapOn(stateWithOutput, "a")
    val (s1, b) = mapOn(s0, "b")
    val (s2, c) = mapOn(s1, "c")
    (s2, a, b, c)

  private def ontop(s: CompositorState, id: WindowId) =
    s.activeWindowList.get(id).exists(_.ontop)

  private def tiles(s: CompositorState) =
    MasterStackLayout.arrange(s.activeTilingConfig, s.activeWindowList, s.focused.get.usableArea)

  private def withoutKeyboard(e: Chunk[ShellEffect]) =
    e.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard])

  test("dispatch: Super+T => ToggleOnTop") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_t), Modifiers.Super, Pressed)), ToggleOnTop: Action)
  }

  for (how, press) <- List("translated" -> translated, "rawKeysym fallback" -> fallback) do
    test(s"Super+T ($how) puts the focused window on top; again puts it back") {
      val (s0, a, b, c) = three
      val (s1, e1, _) = run(s0)(InputHandler.handle(press))
      assert(ontop(s1, c))
      assertEquals(withoutKeyboard(e1), Seq(ShellEffect.SetStackLayer(c, StackLayer.OnTop)))
      assertEquals(s1.activeFocusModel.focused, Some(c))
      assertEquals(tiles(s1), tiles(s0))

      val (s2, e2, _) = run(s1)(InputHandler.handle(press))
      assert(!ontop(s2, c))
      assertEquals(withoutKeyboard(e2), Seq(ShellEffect.SetStackLayer(c, StackLayer.Normal)))
      assertEquals(s2.activeFocusModel.focused, Some(c))
      assertEquals(s2.outputs, s0.outputs)
    }

  test("stackLayer: fullscreen above on-top above normal") {
    val (s0, _, _, c) = three
    val w = s0.activeWindowList.get(c).get
    assertEquals(w.stackLayer, StackLayer.Normal)
    assertEquals(w.copy(ontop = true).stackLayer, StackLayer.OnTop)
    assertEquals(w.copy(fullscreen = true).stackLayer, StackLayer.Fullscreen)
    assertEquals(w.copy(ontop = true, fullscreen = true).stackLayer, StackLayer.Fullscreen)
  }

  test("on top, then fullscreen and back: stays on top") {
    val (s0, _, _, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(translated))
    val (s2, _, _) = run(s1)(InputHandler.handle(superF))
    assertEquals(s2.activeWindowList.get(c).map(_.stackLayer), Some(StackLayer.Fullscreen))
    val (s3, _, _) = run(s2)(InputHandler.handle(superF))
    assertEquals(s3.activeWindowList.get(c).map(_.stackLayer), Some(StackLayer.OnTop))
  }

  test("Super+T on a fullscreen window: keeps the fullscreen layer") {
    val (s0, _, _, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(superF))
    val (s2, e2, _) = run(s1)(InputHandler.handle(translated))
    assert(ontop(s2, c))
    assertEquals(withoutKeyboard(e2), Seq(ShellEffect.SetStackLayer(c, StackLayer.Fullscreen)))
  }

  test("only the focused window changes") {
    val (s0, a, b, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(translated))
    assert(!ontop(s1, a) && !ontop(s1, b))
  }

  test("no focused window: no-op, no focus change") {
    val (s1, e1, _) = run(stateWithOutput)(InputHandler.handle(translated))
    assertEquals(s1.outputs, stateWithOutput.outputs)
    assertEquals(withoutKeyboard(e1), Seq.empty)
    assert(!e1.contains(ShellEffect.ClearKeyboardFocus))
  }

  test("no output: handled, no effects, state unchanged") {
    val (s1, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_t), Modifiers.Super, Pressed)))
    assert(handled)
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1, CompositorState.empty)
  }

  test("help: Super+T has an entry") {
    assertEquals(KeyBindingMap.default.help.count(_.chord == "Super+T"), 1)
  }
