package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.windows.WindowId

/**
 * `Super+Tab` focuses the previously focused window of the active
 * workspace (awesome `awful.client.focus.history.previous()`); pressed again
 * it returns. Every focus change — map, click, keyboard — feeds the history.
 * Driven through [[InputHandler.handle]] so the chord goes through
 * `KeyboardHandler.keyPress`: on the translated keysym and on the
 * `rawKeysym` fallback (translated keysym unbound).
 */
class FocusHistoryChordSpec extends FunSuite with StateHarness:

  private val kid      = KeyboardId("kbd-1")
  private val XKB_Tab  = 0xff09
  private val XKB_j    = 0x006a
  private val NoSymbol = 0x0000

  private def press(sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), Modifiers.Super, 23, 7L)

  /** `stateWithOutput` with `n` windows mapped in turn, and their ids. */
  private def windows(n: Int): (CompositorState, List[WindowId]) =
    (1 to n).foldLeft((stateWithOutput, List.empty[WindowId])) { case ((s, ids), i) =>
      val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(s"w$i"), None))
      (run(s1)(WindowHandler.mapWindow(id, out1, Some(s"w$i"), None))._1, ids :+ id)
    }

  private def focused(s: CompositorState) = s.activeFocusModel.focused
  private def history(s: CompositorState) = s.activeFocusModel.history

  private val chords = List(
    "translated"         -> press(XKB_Tab, XKB_Tab),
    "rawKeysym fallback" -> press(NoSymbol, XKB_Tab),
  )

  test("dispatch: Super+Tab => FocusHistoryBack") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_Tab), Modifiers.Super, Pressed)), FocusHistoryBack: Action)
  }

  test("map feeds the history: last mapped first") {
    val (s, ids) = windows(3)
    assertEquals(history(s), ids.reverse)
  }

  chords.foreach { case (how, p) =>
    test(s"Super+Tab ($how) focuses the previous window, and pressed again returns") {
      val (s, ids) = windows(3)
      val (s1, e1, _) = run(s)(InputHandler.handle(p))
      assertEquals(focused(s1), Some(ids(1)))
      assert(e1.contains(ShellEffect.SetKeyboardFocus(ids(1))), e1)
      assert(!e1.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e1)
      val (s2, e2, _) = run(s1)(InputHandler.handle(p))
      assertEquals(focused(s2), Some(ids(2)))
      assert(e2.contains(ShellEffect.SetKeyboardFocus(ids(2))), e2)
    }

    test(s"Super+Tab ($how) with one window: no effects, focus kept") {
      val (s, ids) = windows(1)
      val (s1, e1, _) = run(s)(InputHandler.handle(p))
      assertEquals(focused(s1), Some(ids(0)))
      assertEquals(e1.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]), Seq.empty)
    }
  }

  test("keyboard focus (Super+J) feeds the history") {
    val (s, ids) = windows(3)
    val (s1, _, _) = run(s)(InputHandler.handle(press(XKB_j, XKB_j)))
    val f = focused(s1).get
    assertEquals(history(s1).head, f)
    assertEquals(history(s1)(1), ids(2))
    val (s2, _, _) = run(s1)(InputHandler.handle(press(XKB_Tab, XKB_Tab)))
    assertEquals(focused(s2), Some(ids(2)))
  }

  test("click focus (requestFocus) feeds the history") {
    val (s, ids) = windows(3)
    val s1 = run(s)(WindowActions.requestFocus(ids(0)))._1
    assertEquals(history(s1), List(ids(0), ids(2), ids(1)))
    val (s2, _, _) = run(s1)(InputHandler.handle(press(XKB_Tab, XKB_Tab)))
    assertEquals(focused(s2), Some(ids(2)))
  }

  test("a closed window leaves the history; Super+Tab skips to the next entry") {
    val (s, ids) = windows(3)
    val s1 = run(run(s)(WindowHandler.unmapWindow(ids(1)))._1)(WindowHandler.destroyWindow(ids(1)))._1
    assert(!history(s1).contains(ids(1)), history(s1))
    assertEquals(focused(s1), Some(ids(2)))
    val (s2, _, _) = run(s1)(InputHandler.handle(press(XKB_Tab, XKB_Tab)))
    assertEquals(focused(s2), Some(ids(0)))
  }

  test("destroy without unmap still removes the window from the history") {
    val (s, ids) = windows(3)
    val s1 = run(s)(WindowHandler.destroyWindow(ids(1)))._1
    assertEquals(history(s1), List(ids(2), ids(0)))
  }

  test("history is per workspace: a window moved away leaves it") {
    val (s, ids) = windows(3)
    val (s1, _, _) = run(s)(WorkspaceHandler.moveWindowToWorkspace(core.output.WorkspaceId(2)))
    assert(!history(s1).contains(ids(2)), history(s1))
    val ws2 = s1.outputs(out1).workspaces(core.output.WorkspaceId(2))
    assertEquals(ws2.focus.history, List(ids(2)))
  }

  test("no output: handled, no effects, state unchanged") {
    val (s1, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_Tab), Modifiers.Super, Pressed)))
    assert(handled)
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1, CompositorState.empty)
  }

  test("help: Super+Tab has an entry") {
    assert(KeyBindingMap.default.helpBindings.exists(_._2.contains(KeyBinding(Modifiers.Super, KeySym(XKB_Tab)))))
  }
