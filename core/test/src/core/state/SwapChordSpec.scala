package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.windows.WindowId

/**
 * `Super+Shift+J` swaps the focused window with the next one,
 * `Super+Shift+K` with the previous one (awesome `client.swap.byidx(±1)`).
 * Both wrap, focus stays on the moved window and the output is retiled.
 * Driven through [[InputHandler.handle]] so each chord goes through
 * `KeyboardHandler.keyPress`: on the translated keysym (with Shift held,
 * xkb gives the uppercase `J`/`K`) and on the `rawKeysym` fallback (`j`/`k`).
 */
class SwapChordSpec extends FunSuite with StateHarness:

  private val kid       = KeyboardId("kbd-1")
  private val XKB_j     = 0x006a
  private val XKB_k     = 0x006b
  private val XKB_J     = 0x004a
  private val XKB_K     = 0x004b
  private val SupShift  = Modifiers.Super | Modifiers.Shift

  private def press(sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), SupShift, 45, 7L)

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

  // (label, J press, K press): lowercase is the bound keysym; Shift makes xkb
  // translate to uppercase, so the binding matches through `rawKeysym`.
  private val chords = List(
    "translated"         -> ((press(XKB_j, XKB_j), press(XKB_k, XKB_k))),
    "rawKeysym fallback" -> ((press(XKB_J, XKB_j), press(XKB_K, XKB_k))),
  )

  test("dispatch: Super+Shift+J => SwapNext, Super+Shift+K => SwapPrev") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_j), SupShift, Pressed)), SwapNext: Action)
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_k), SupShift, Pressed)), SwapPrev: Action)
  }

  chords.foreach { case (how, (j, k)) =>
    test(s"Super+Shift+J ($how) swaps with the next window, keeps focus, retiles, wraps") {
      val (s0, ids) = windows(3)
      val s = focusOn(s0, ids(1))
      val (s1, e1, _) = run(s)(InputHandler.handle(j))
      assertEquals(order(s1), List(ids(0), ids(2), ids(1)))
      assertEquals(focused(s1), Some(ids(1)))
      assert(e1.contains(ShellEffect.RetileOutput(out1)), e1)
      assert(!e1.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e1)
      assert(!e1.contains(ShellEffect.ClearKeyboardFocus), e1)
      val s2 = run(s1)(InputHandler.handle(j))._1 // last -> wraps to the front
      assertEquals(order(s2), List(ids(1), ids(2), ids(0)))
      assertEquals(focused(s2), Some(ids(1)))
    }

    test(s"Super+Shift+K ($how) swaps with the previous window, keeps focus, wraps") {
      val (s0, ids) = windows(3)
      val s = focusOn(s0, ids(1))
      val (s1, e1, _) = run(s)(InputHandler.handle(k))
      assertEquals(order(s1), List(ids(1), ids(0), ids(2)))
      assertEquals(focused(s1), Some(ids(1)))
      assert(e1.contains(ShellEffect.RetileOutput(out1)), e1)
      val s2 = run(s1)(InputHandler.handle(k))._1 // first -> wraps to the end
      assertEquals(order(s2), List(ids(2), ids(0), ids(1)))
      assertEquals(focused(s2), Some(ids(1)))
    }
  }

  test("Super+Shift+J then Super+Shift+K restores the order") {
    val (s0, ids) = windows(4)
    val s = focusOn(s0, ids(3))
    val s1 = run(s)(InputHandler.handle(press(XKB_j, XKB_j)))._1
    val s2 = run(s1)(InputHandler.handle(press(XKB_k, XKB_k)))._1
    assertNotEquals(order(s1), order(s))
    assertEquals(order(s2), order(s))
  }

  test("one window, no window, no focus, or no output: no effects, focus kept") {
    val (one, _) = windows(1)
    val (three, _) = windows(3)
    val unfocused = three.updateOutput(out1)(_.updateActive(w => w.copy(focus = w.focus.copy(focused = None))))
    List(one, stateWithOutput, unfocused, CompositorState.empty).foreach { s =>
      List(XKB_j, XKB_k).foreach { sym =>
        val (s1, effects, handled) = run(s)(KeyActionHandler.handleKey(KeyEvent(KeySym(sym), SupShift, Pressed)))
        assert(handled)
        assertEquals(effects.toSeq, Seq.empty)
        assertEquals(s1, s)
      }
    }
  }

  test("help: Super+Shift+J and Super+Shift+K have entries") {
    List(XKB_j, XKB_k).foreach { sym =>
      assert(KeyBindingMap.default.helpBindings.exists(_._2.contains(KeyBinding(SupShift, KeySym(sym)))))
    }
  }
