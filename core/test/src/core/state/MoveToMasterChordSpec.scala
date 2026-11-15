package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.windows.WindowId

/**
 * `Super+Ctrl+Return` swaps the focused window with the master
 * (first window in the order; awesome `c:swap(awful.client.getmaster())`).
 * Focus stays on the moved window; already master is a no-op that keeps
 * focus. Driven through [[InputHandler.handle]] so the chord goes through
 * `KeyboardHandler.keyPress`: on the translated keysym and on the
 * `rawKeysym` fallback (translated keysym unbound).
 */
class MoveToMasterChordSpec extends FunSuite with StateHarness:

  private val kid        = KeyboardId("kbd-1")
  private val XKB_Return = 0xff0d
  private val NoSymbol   = 0x0000
  private val SupCtrl    = Modifiers.Super | Modifiers.Ctrl

  private def press(sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), SupCtrl, 36, 7L)

  /** `stateWithOutput` with `n` mapped windows and their `windows.ordered` ids. */
  private def windows(n: Int): (CompositorState, List[WindowId]) =
    val s = (1 to n).foldLeft(stateWithOutput) { (s, i) =>
      val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(s"w$i"), None))
      run(s1)(WindowHandler.mapWindow(id, out1, Some(s"w$i"), None))._1
    }
    (s, s.outputs(out1).active.windows.ordered)

  private def focusOn(s: CompositorState, id: WindowId): CompositorState =
    run(s)(WindowActions.requestFocus(id))._1

  private def order(s: CompositorState) = s.outputs(out1).active.windows.ordered
  private def focused(s: CompositorState) = s.activeFocusModel.focused

  private val chords = List(
    "translated"         -> press(XKB_Return, XKB_Return),
    "rawKeysym fallback" -> press(NoSymbol, XKB_Return),
  )

  test("dispatch: Super+Ctrl+Return => MoveToMaster") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_Return), SupCtrl, Pressed)), MoveToMaster: Action)
  }

  chords.foreach { case (how, p) =>
    test(s"Super+Ctrl+Return ($how) swaps the focused window with the master, keeps focus, retiles") {
      val (s0, ids) = windows(4)
      val s = focusOn(s0, ids(2))
      val (s1, e1, _) = run(s)(InputHandler.handle(p))
      assertEquals(order(s1), List(ids(2), ids(1), ids(0), ids(3)))
      assertEquals(focused(s1), Some(ids(2)))
      assert(e1.contains(ShellEffect.RetileOutput(out1)), e1)
      assert(!e1.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e1)
      assert(!e1.contains(ShellEffect.ClearKeyboardFocus), e1)
    }

    test(s"Super+Ctrl+Return ($how) on the master: no effects, focus kept") {
      val (s0, ids) = windows(3)
      val s = focusOn(s0, ids(0))
      val (s1, e1, _) = run(s)(InputHandler.handle(p))
      assertEquals(s1.outputs(out1).active, s.outputs(out1).active)
      assertEquals(focused(s1), Some(ids(0)))
      // InputHandler's own SetActiveKeyboard aside: no retile, no forward, focus kept
      assertEquals(e1.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]), Seq.empty)
    }
  }

  test("one window, no window, no focus, or no output: no effects, focus kept") {
    val (one, _) = windows(1)
    val (three, _) = windows(3)
    val unfocused = three.updateOutput(out1)(_.updateActive(w => w.copy(focus = w.focus.copy(focused = None))))
    List(one, stateWithOutput, unfocused, CompositorState.empty).foreach { s =>
      val (s1, effects, handled) = run(s)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_Return), SupCtrl, Pressed)))
      assert(handled)
      assertEquals(effects.toSeq, Seq.empty)
      assertEquals(s1, s)
    }
  }

  test("help: Super+Ctrl+Return has an entry") {
    assert(KeyBindingMap.default.helpBindings.exists(_._2.contains(KeyBinding(SupCtrl, KeySym(XKB_Return)))))
  }
