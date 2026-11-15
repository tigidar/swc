package core.state

import munit.FunSuite
import core.input.*
import core.output.{OutputId, WorkspaceId}
import core.windows.WindowId

/**
 * A key that does nothing keeps keyboard focus. Each no-op path
 * emits no effect, so the shell never sees a `ClearKeyboardFocus` and the
 * focused window keeps the keyboard (awesome never drops focus on a no-op).
 */
class NoOpFocusSpec extends FunSuite, StateHarness:

  private val XKB_F1 = 0xffbe

  private def key(sym: Int, mods: Modifiers) = KeyEvent(KeySym(sym), mods, Pressed)

  /** `stateWithOutput` with one mapped window, focused. */
  private def oneWindow(s0: CompositorState = stateWithOutput, on: OutputId = out1): (CompositorState, WindowId) =
    val (s1, _, id) = run(s0)(WindowHandler.createWindow(Some("w"), None))
    val (s2, _, _)  = run(s1)(WindowHandler.mapWindow(id, on, Some("w"), None))
    (s2, id)

  private def withOutputs(n: Int): CompositorState =
    (0 until n).foldLeft(CompositorState.empty) { (s, i) =>
      run(s)(OutputHandler.addOutput(OutputId(s"OUT-$i"), 1920, 1080, 1920 * i, 0))._1
    }

  /** Run a key and assert it was consumed, emitted nothing and kept focus. */
  private def assertKeepsFocus(s: CompositorState, id: WindowId, ev: KeyEvent)(using munit.Location): Unit =
    val (s1, effects, handled) = run(s)(KeyActionHandler.handleKey(ev))
    assert(handled)
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1.activeFocusModel.focused, Some(id))
    assertEquals(s1.focusedOutput, s.focusedOutput)

  test("Super+<active workspace> keeps focus") {
    val (s, id) = oneWindow()
    assertKeepsFocus(s, id, key(0x0031, Modifiers.Super))
  }

  test("Super+J with one window keeps focus") {
    val (s, id) = oneWindow()
    assertKeepsFocus(s, id, key(0x006a, Modifiers.Super))
  }

  test("Super+F5 with 4 outputs keeps focus") {
    val (s, id) = oneWindow(withOutputs(4), OutputId("OUT-0"))
    assertKeepsFocus(s, id, key(XKB_F1 + 4, Modifiers.Super))
  }

  test("Super+Shift+F<same output> keeps focus") {
    val (s, id) = oneWindow(withOutputs(2), OutputId("OUT-0"))
    assertKeepsFocus(s, id, key(XKB_F1, Modifiers.Super | Modifiers.Shift))
  }

  test("Super+Shift+F5 with 2 outputs keeps focus") {
    val (s, id) = oneWindow(withOutputs(2), OutputId("OUT-0"))
    assertKeepsFocus(s, id, key(XKB_F1 + 4, Modifiers.Super | Modifiers.Shift))
  }

  test("moving the focused window to its own workspace is a no-op") {
    val (s, id) = oneWindow()
    val (s1, effects, _) = run(s)(WorkspaceHandler.moveWindowToWorkspace(WorkspaceId(1)))
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1, s)
  }

  test("no-op actions on an empty workspace emit nothing") {
    val s = stateWithOutput
    val actions = List(
      WindowActions.toggleFloating, WindowActions.toggleFullscreen, WindowActions.cycleFocus,
      WindowActions.requestFocus(WindowId(99)),
      WorkspaceHandler.moveWindowToWorkspace(WorkspaceId(2)),
      WorkspaceHandler.moveWindowToOutputByIndex(0),
    )
    actions.foreach { a =>
      val (_, effects, _) = run(s)(a)
      assertEquals(effects.toSeq, Seq.empty)
    }
    val (_, closeEffects, _) = run(s)(KeyActionHandler.handleKey(key(0x0063, Modifiers.Super | Modifiers.Shift)))
    assertEquals(closeEffects.toSeq, Seq.empty)
  }

  test("actions with no focused output emit nothing") {
    val s = CompositorState.empty
    val actions = List(
      WindowActions.toggleFloating, WindowActions.toggleFullscreen, WindowActions.cycleFocus,
      WorkspaceHandler.switchWorkspace(WorkspaceId(2)), WorkspaceHandler.cycleWorkspace(1),
      WorkspaceHandler.moveWindowToWorkspace(WorkspaceId(2)),
      WorkspaceHandler.moveWindowToOutputByIndex(0), OutputHandler.focusOutputByIndex(0),
    )
    actions.foreach { a =>
      val (_, effects, _) = run(s)(a)
      assertEquals(effects.toSeq, Seq.empty)
    }
  }

  test("a window mapped on a hidden workspace does not clear focus") {
    val (s, id) = oneWindow()
    val ruleCfg = cfg.copy(windowRules = List(WindowRule("bg", workspace = Some(3))))
    val (s1, _, bg) = run(s)(WindowHandler.createWindow(Some("bg"), Some("bg")))
    val (s2, effects, _) = core.state.EventHandler.run(ruleCfg, s1)(WindowHandler.mapWindow(bg, out1, Some("bg"), Some("bg")))
    assert(!effects.toSeq.contains(ShellEffect.ClearKeyboardFocus), effects.toSeq.toString)
    assert(!effects.toSeq.contains(ShellEffect.SetKeyboardFocus(bg)), effects.toSeq.toString)
    assertEquals(s2.activeFocusModel.focused, Some(id))
  }

  test("a window unmapped or destroyed on a hidden workspace does not touch focus") {
    val (s, id) = oneWindow()
    val (s1, _, other) = run(s)(WindowHandler.createWindow(Some("o"), None))
    val (s2, _, _) = run(s1)(WindowHandler.mapWindow(other, out1, Some("o"), None))
    val (s3, _, _) = run(s2)(WorkspaceHandler.moveWindowToWorkspace(WorkspaceId(3)))
    val (s4, _, _) = run(s3)(WindowActions.requestFocus(id))
    val (s5, unmapEffects, _) = run(s4)(WindowHandler.unmapWindow(other))
    assertEquals(unmapEffects.toSeq, Seq(ShellEffect.RetileOutput(out1)))
    val (_, destroyEffects, _) = run(s5)(WindowHandler.destroyWindow(other))
    assertEquals(destroyEffects.toSeq, Seq(ShellEffect.RetileOutput(out1)))
  }

  test("closing the last window still clears focus") {
    val (s, id) = oneWindow()
    val (_, effects, _) = run(s)(WindowHandler.unmapWindow(id))
    assert(effects.toSeq.contains(ShellEffect.ClearKeyboardFocus))
  }

  test("switching to an empty workspace still clears focus") {
    val (s, _) = oneWindow()
    val (_, effects, _) = run(s)(WorkspaceHandler.switchWorkspace(WorkspaceId(2)))
    assert(effects.toSeq.contains(ShellEffect.ClearKeyboardFocus))
  }
