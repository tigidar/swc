package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.windows.WindowId

/**
 * `Super+K` focuses the previous window, `Super+J` the next
 * (awesome `focus.byidx(-1)` / `focus.byidx(1)`). Both wrap and walk the
 * active workspace's window order, floating and fullscreen windows included.
 * Driven through [[InputHandler.handle]] so each chord goes through
 * `KeyboardHandler.keyPress`: on the translated keysym, then on the
 * `rawKeysym` fallback.
 */
class FocusPrevSpec extends FunSuite with StateHarness:

  private val kid       = KeyboardId("kbd-1")
  private val XKB_j     = 0x006a
  private val XKB_k     = 0x006b
  private val XKB_NoSym = 0x0000

  private def press(sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), Modifiers.Super, 45, 7L)

  /**
   * `stateWithOutput` with `n` mapped windows, and their ids in the active
   * workspace's `windows.ordered` (newest first, the layout's order).
   */
  private def windows(n: Int): (CompositorState, List[WindowId]) =
    val s = (1 to n).foldLeft(stateWithOutput) { (s, i) =>
      val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(s"w$i"), None))
      run(s1)(WindowHandler.mapWindow(id, out1, Some(s"w$i"), None))._1
    }
    (s, s.outputs(out1).active.windows.ordered)

  private def focusOn(s: CompositorState, id: WindowId): CompositorState =
    run(s)(WindowActions.requestFocus(id))._1

  private def focused(s: CompositorState) = s.activeFocusModel.focused

  private val chords = List("translated" -> ((k: Int) => press(k, k)),
                            "rawKeysym fallback" -> ((k: Int) => press(XKB_NoSym, k)))

  test("dispatch: Super+K => FocusPrev, Super+J => FocusNext") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_k), Modifiers.Super, Pressed)), FocusPrev: Action)
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_j), Modifiers.Super, Pressed)), FocusNext: Action)
  }

  chords.foreach { case (how, ev) =>
    test(s"Super+K ($how) focuses the previous window and wraps") {
      val (s0, ids) = windows(3)
      val s = focusOn(s0, ids(1))
      val (s1, e1, _) = run(s)(InputHandler.handle(ev(XKB_k)))
      assertEquals(focused(s1), Some(ids(0)))
      assert(e1.contains(ShellEffect.SetKeyboardFocus(ids(0))), e1)
      assert(!e1.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e1)
      val (s2, _, _) = run(s1)(InputHandler.handle(ev(XKB_k)))
      assertEquals(focused(s2), Some(ids(2)))
    }

    test(s"Super+J ($how) focuses the next window and wraps") {
      val (s0, ids) = windows(3)
      val s = focusOn(s0, ids(1))
      val (s1, _, _) = run(s)(InputHandler.handle(ev(XKB_j)))
      assertEquals(focused(s1), Some(ids(2)))
      val (s2, _, _) = run(s1)(InputHandler.handle(ev(XKB_j)))
      assertEquals(focused(s2), Some(ids(0)))
    }
  }

  test("Super+K then Super+J returns to the start") {
    val (s0, ids) = windows(4)
    val s = focusOn(s0, ids(2))
    val s1 = run(s)(InputHandler.handle(press(XKB_k, XKB_k)))._1
    val s2 = run(s1)(InputHandler.handle(press(XKB_j, XKB_j)))._1
    assertEquals(focused(s1), Some(ids(1)))
    assertEquals(focused(s2), Some(ids(2)))
  }

  test("floating and fullscreen windows take part") {
    val (s0, ids) = windows(3)
    val sFloat = run(focusOn(s0, ids(0)))(WindowActions.toggleFloating)._1
    val sFs    = run(focusOn(sFloat, ids(2)))(WindowActions.toggleFullscreen)._1
    val ws = sFs.outputs(out1).active
    assert(ws.windows.get(ids(0)).exists(_.floating))
    assert(ws.windows.get(ids(2)).exists(_.fullscreen))
    val s1 = run(focusOn(sFs, ids(1)))(InputHandler.handle(press(XKB_k, XKB_k)))._1
    assertEquals(focused(s1), Some(ids(0)))
    val s2 = run(s1)(InputHandler.handle(press(XKB_k, XKB_k)))._1
    assertEquals(focused(s2), Some(ids(2)))
  }

  test("Super+K with one window keeps focus and emits nothing") {
    val (s, ids) = windows(1)
    val (s1, effects, _) = run(s)(InputHandler.handle(press(XKB_k, XKB_k)))
    assertEquals(focused(s1), Some(ids(0)))
    assert(!effects.contains(ShellEffect.ClearKeyboardFocus), effects)
    assert(!effects.exists(_.isInstanceOf[ShellEffect.SetKeyboardFocus]), effects)
  }

  test("Super+K with no window, or no output, emits no ClearKeyboardFocus") {
    List(stateWithOutput, CompositorState.empty).foreach { s =>
      val (_, effects, handled) = run(s)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_k), Modifiers.Super, Pressed)))
      assert(handled)
      assertEquals(effects.toSeq, Seq.empty)
    }
  }

  test("Super+K with no focused window focuses the last one") {
    val (s0, ids) = windows(3)
    val s = s0.updateOutput(out1)(_.updateActive(w => w.copy(focus = w.focus.copy(focused = None))))
    val s1 = run(s)(InputHandler.handle(press(XKB_k, XKB_k)))._1
    assertEquals(focused(s1), Some(ids(2)))
  }

  test("help: Super+K has its own entry") {
    val entry = KeyBindingMap.default.helpBindings.find(_._2.contains(KeyBinding(Modifiers.Super, KeySym(XKB_k))))
    assert(entry.isDefined)
  }
