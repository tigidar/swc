package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.output.WorkspaceId

/**
 * `Super+Ctrl+Shift+1..9` moves the focused window to workspace n
 * on the focused output and switches the output to n; the window keeps
 * keyboard focus. No focused window, or already on n, is a no-op that keeps
 * focus. Driven through [[InputHandler.handle]] so the chord goes through
 * `KeyboardHandler.keyPress`: on the translated keysym and on the
 * `rawKeysym` fallback (Shift+digit translates to a symbol, e.g. `!`).
 */
class MoveToWorkspaceFollowChordSpec extends FunSuite with StateHarness:

  private val kid          = KeyboardId("kbd-1")
  private val XKB_1        = 0x0031
  private val SymbolForOne = 0x0021 // '!' — Shift+1 on a US layout
  private val SupCtrlShift = Modifiers.Super | Modifiers.Ctrl | Modifiers.Shift

  private def key(sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), SupCtrlShift, 10, 7L)

  private def digit(n: Int) = XKB_1 + n - 1

  private val chords: List[(String, Int => InputEvent)] = List(
    "translated"         -> (n => key(digit(n), digit(n))),
    "rawKeysym fallback" -> (n => key(SymbolForOne + n - 1, digit(n))),
  )

  private def mapOn(s: CompositorState, name: String) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(name), None))
    (run(s1)(WindowHandler.mapWindow(id, out1, Some(name), None))._1, id)

  private def windowsOn(s: CompositorState, ws: Int) =
    s.outputs(out1).workspaces(WorkspaceId(ws)).windows.ordered

  test("dispatch: Super+Ctrl+Shift+1..9 => MoveToWorkspaceAndFollow(n)") {
    (1 to 9).foreach { n =>
      assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(digit(n)), SupCtrlShift, Pressed)), MoveToWorkspaceAndFollow(n): Action)
    }
  }

  chords.foreach { case (how, press) =>
    test(s"Super+Ctrl+Shift+3 ($how) moves the window to workspace 3 and follows, focus kept") {
      val (s0, a) = mapOn(stateWithOutput, "a")
      val (s1, b) = mapOn(s0, "b")
      val moved  = s1.activeFocusModel.focused.get
      val stayed = if moved == a then b else a
      val (s2, e2, _) = run(s1)(InputHandler.handle(press(3)))
      assertEquals(s2.outputs(out1).activeWorkspace, WorkspaceId(3))
      assertEquals(s2.outputs(out1).previousWorkspace, Some(WorkspaceId(1)))
      assertEquals(windowsOn(s2, 3), List(moved))
      assertEquals(windowsOn(s2, 1), List(stayed))
      assertEquals(s2.activeFocusModel.focused, Some(moved))
      assert(e2.contains(ShellEffect.HideWindow(stayed)), e2)
      assert(e2.contains(ShellEffect.ShowWindow(moved)), e2)
      assert(!e2.contains(ShellEffect.HideWindow(moved)), e2)
      assert(e2.contains(ShellEffect.RetileOutput(out1)), e2)
      assertEquals(e2.toSeq.collect { case f: ShellEffect.SetKeyboardFocus => f }, Seq(ShellEffect.SetKeyboardFocus(moved)))
      assert(!e2.contains(ShellEffect.ClearKeyboardFocus), e2)
      assert(!e2.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e2)
    }

    test(s"Super+Ctrl+Shift+9 ($how) with the only window: source empties, no ClearKeyboardFocus") {
      val (s0, w) = mapOn(stateWithOutput, "w")
      val (s1, e1, _) = run(s0)(InputHandler.handle(press(9)))
      assertEquals(s1.outputs(out1).activeWorkspace, WorkspaceId(9))
      assertEquals(windowsOn(s1, 1), Nil)
      assertEquals(windowsOn(s1, 9), List(w))
      assertEquals(s1.activeFocusModel.focused, Some(w))
      assert(e1.contains(ShellEffect.SetKeyboardFocus(w)), e1)
      assert(!e1.contains(ShellEffect.ClearKeyboardFocus), e1)
    }

    test(s"Super+Ctrl+Shift+1 ($how) on workspace 1: no-op, focus kept") {
      val (s0, w) = mapOn(stateWithOutput, "w")
      val (s1, e1, _) = run(s0)(InputHandler.handle(press(1)))
      assertEquals(s1.outputs(out1).activeWorkspace, WorkspaceId(1))
      assertEquals(windowsOn(s1, 1), List(w))
      assertEquals(s1.activeFocusModel.focused, Some(w))
      assertEquals(e1.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]), Seq.empty)
    }

    test(s"Super+Ctrl+Shift+4 ($how) with no focused window: no-op, workspace kept") {
      val (s1, e1, _) = run(stateWithOutput)(InputHandler.handle(press(4)))
      assertEquals(s1.outputs(out1).activeWorkspace, WorkspaceId(1))
      assertEquals(e1.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]), Seq.empty)
      assert(!e1.contains(ShellEffect.ClearKeyboardFocus), e1)
    }
  }

  test("Super+Shift+3 still moves without following") {
    val (s0, w) = mapOn(stateWithOutput, "w")
    val (s1, e1, _) = run(s0)(InputHandler.handle(InputEvent.KeyPress(kid, KeySym(0x0023), KeySym(digit(3)), Modifiers.Super | Modifiers.Shift, 10, 7L)))
    assertEquals(s1.outputs(out1).activeWorkspace, WorkspaceId(1))
    assertEquals(windowsOn(s1, 3), List(w))
    assert(e1.contains(ShellEffect.HideWindow(w)), e1)
  }

  test("no output: handled, no effects, state unchanged") {
    val (s1, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(digit(2)), SupCtrlShift, Pressed)))
    assert(handled)
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1, CompositorState.empty)
  }

  test("help: Super+Ctrl+Shift+1..9 has one entry") {
    assertEquals(KeyBindingMap.default.help.count(_.chord == "Super+Ctrl+Shift+1..9"), 1)
    (1 to 9).foreach { n =>
      assert(KeyBindingMap.default.helpBindings.exists(_._2.contains(KeyBinding(SupCtrlShift, KeySym(digit(n))))), n)
    }
  }
