package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.ipc.IpcDispatch
import swc.ipc.{ListWindows, WindowsListed}
import core.output.{OutputId, WorkspaceId}
import core.windows.WindowId

/**
 * An xdg-activation-v1 request for a window without keyboard
 * focus marks it urgent (no focus stealing); focusing it clears urgency.
 * `Super+U` (awesome `awful.client.urgent.jumpto`) focuses the oldest
 * urgent window, switching output and workspace to it; none is a no-op that
 * keeps focus. The chord goes through `KeyboardHandler.keyPress` on the
 * translated keysym and on the `rawKeysym` fallback.
 */
class UrgentChordSpec extends FunSuite with StateHarness:

  private val kid      = KeyboardId("kbd-1")
  private val XKB_u    = 0x0075
  private val XKB_j    = 0x006a
  private val NoSymbol = 0x0000
  private val out2     = OutputId("DP-1")

  private def press(sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), Modifiers.Super, 30, 7L)

  private val chords = List(
    "translated"         -> press(XKB_u, XKB_u),
    "rawKeysym fallback" -> press(NoSymbol, XKB_u),
  )
  private val superU = press(XKB_u, XKB_u)

  private def mapOn(s: CompositorState, o: OutputId, name: String) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(name), None))
    (run(s1)(WindowHandler.mapWindow(id, o, Some(name), None))._1, id)

  /** Three windows a, b, c on workspace 1; c (mapped last) is focused. */
  private def three: (CompositorState, WindowId, WindowId, WindowId) =
    val (s0, a) = mapOn(stateWithOutput, out1, "a")
    val (s1, b) = mapOn(s0, out1, "b")
    val (s2, c) = mapOn(s1, out1, "c")
    (s2, a, b, c)

  private def activate(s: CompositorState, id: WindowId) =
    run(s)(UrgencyHandler.activationRequest(id))

  private def urgent(s: CompositorState, id: WindowId): Boolean =
    s.findWindow(id).flatMap((o, w) => s.outputs(o).workspaces(w).windows.get(id)).exists(_.urgent)

  private def drive(s: CompositorState, e: InputEvent) =
    val (s1, effects, _) = run(s)(InputHandler.handle(e))
    (s1, effects.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]))

  test("dispatch: Super+U => JumpToUrgent") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_u), Modifiers.Super, Pressed)), JumpToUrgent: Action)
  }

  // ── Activation requests ─────────────────────────────────────────────

  test("activation of an unfocused window: urgent, focus stays, no effects") {
    val (s0, a, _, c) = three
    val (s1, effects, _) = activate(s0, a)
    assert(urgent(s1, a))
    assertEquals(s1.urgentOrder, List(a))
    assertEquals(s1.activeFocusModel.focused, Some(c))
    assertEquals(effects.toSeq, Seq.empty)
  }

  test("InputEvent.RequestActivate routes to the activation request") {
    val (s0, a, _, c) = three
    val (s1, effects, _) = run(s0)(InputHandler.handle(InputEvent.RequestActivate(a)))
    assert(urgent(s1, a))
    assertEquals(s1.activeFocusModel.focused, Some(c))
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1.lastActivityMs, s0.lastActivityMs)
  }

  test("activation of the focused window: not urgent") {
    val (s0, _, _, c) = three
    val (s1, _, _) = activate(s0, c)
    assert(!urgent(s1, c))
    assertEquals(s1.urgentOrder, Nil)
  }

  test("activation of an unknown window: state unchanged") {
    val (s0, _, _, _) = three
    assertEquals(activate(s0, WindowId(99L))._1, s0)
  }

  test("a second activation keeps the window's place in the order") {
    val (s0, a, b, _) = three
    val s1 = activate(activate(activate(s0, a)._1, b)._1, a)._1
    assertEquals(s1.urgentOrder, List(a, b))
  }

  test("focusing an urgent window clears it (Super+J)") {
    val (s0, a, b, c) = three
    val s1 = activate(s0, a)._1
    // Focus order cycles from c to the next window in the list; drive until a.
    val s2 = Iterator.iterate(s1)(s => drive(s, press(XKB_j, XKB_j))._1)
      .find(_.activeFocusModel.focused.contains(a)).get
    assert(!urgent(s2, a))
    assertEquals(s2.urgentOrder, Nil)
  }

  test("closing an urgent window drops it from the order") {
    val (s0, a, _, _) = three
    val s1 = activate(s0, a)._1
    val (s2, _, _) = run(s1)(WindowHandler.destroyWindow(a))
    assertEquals(s2.urgentOrder, Nil)
  }

  test("IPC list-windows carries urgent") {
    val (s0, a, b, _) = three
    val s1 = activate(s0, a)._1
    val (_, _, resp) = run(s1)(IpcDispatch.dispatch(ListWindows))
    val infos = resp.asInstanceOf[WindowsListed].windows.map(w => w.id -> w.urgent).toMap
    assertEquals(infos(WindowId.value(a)), true)
    assertEquals(infos(WindowId.value(b)), false)
  }

  // ── Super+U ─────────────────────────────────────────────────────────

  for (how, chord) <- chords do
    test(s"Super+U ($how) focuses the urgent window on the active workspace") {
      val (s0, a, _, _) = three
      val s1 = activate(s0, a)._1
      val (s2, effects) = drive(s1, chord)
      assertEquals(s2.activeFocusModel.focused, Some(a))
      assert(!urgent(s2, a))
      assertEquals(s2.urgentOrder, Nil)
      assertEquals(effects, Seq(ShellEffect.SetKeyboardFocus(a)))
    }

  test("Super+U takes the oldest urgent window first") {
    val (s0, a, b, _) = three
    val s1 = activate(activate(s0, b)._1, a)._1
    val (s2, _) = drive(s1, superU)
    assertEquals(s2.activeFocusModel.focused, Some(b))
    val (s3, _) = drive(s2, superU)
    assertEquals(s3.activeFocusModel.focused, Some(a))
    val (s4, e4) = drive(s3, superU)
    assertEquals(s4.outputs, s3.outputs)
    assertEquals(e4, Seq.empty)
  }

  test("Super+U switches to the urgent window's workspace") {
    val (s0, a, b, c) = three
    val (s1, _, _) = run(s0)(WorkspaceHandler.switchWorkspace(WorkspaceId(2)))
    val (s2, d) = mapOn(s1, out1, "d")
    val s3 = activate(s2, a)._1
    val (s4, effects) = drive(s3, superU)
    assertEquals(s4.outputs(out1).activeWorkspace, WorkspaceId(1))
    assertEquals(s4.activeFocusModel.focused, Some(a))
    assert(!urgent(s4, a))
    assert(effects.contains(ShellEffect.HideWindow(d)))
    assert(List(a, b, c).forall(id => effects.contains(ShellEffect.ShowWindow(id))))
    assertEquals(effects.collect { case f: ShellEffect.SetKeyboardFocus => f }, Seq(ShellEffect.SetKeyboardFocus(a)))
    assert(!effects.contains(ShellEffect.ClearKeyboardFocus))
  }

  test("Super+U focuses the urgent window's output and warps the cursor") {
    val (s0, a, _, c) = three
    val s1 = run(s0)(OutputHandler.addOutput(out2, 1920, 1080, 1920, 0))._1
    val (s2, e) = mapOn(s1, out2, "e")
    val s3 = run(s2)(OutputHandler.focusOutputByIndex(0))._1
    assertEquals(s3.focusedOutput, Some(out1))
    val s4 = activate(s3, e)._1
    assert(urgent(s4, e))
    val (s5, effects) = drive(s4, superU)
    assertEquals(s5.focusedOutput, Some(out2))
    assertEquals(s5.activeFocusModel.focused, Some(e))
    assertEquals(effects, Seq(ShellEffect.WarpCursor(1920 + 960, 540), ShellEffect.SetKeyboardFocus(e)))
    assert(!urgent(s5, e))
    // out1 keeps its own focus
    assertEquals(s5.outputs(out1).active.focus.focused, Some(c))
  }

  test("Super+U restores a minimized urgent window") {
    val (s0, a, _, c) = three
    val (s1, _, _) = run(s0)(WindowActions.minimize(a))
    val s2 = activate(s1, a)._1
    val (s3, effects) = drive(s2, superU)
    val win = s3.activeWindowList.get(a).get
    assert(!win.minimized)
    assert(!s3.activeWorkspace.get.minimized.contains(a))
    assertEquals(s3.activeFocusModel.focused, Some(a))
    assertEquals(effects, Seq(ShellEffect.ShowWindow(a), ShellEffect.RetileOutput(out1), ShellEffect.SetKeyboardFocus(a)))
  }

  test("no urgent window: no-op, keeps focus") {
    val (s0, _, _, c) = three
    val (s1, effects) = drive(s0, superU)
    assertEquals(s1.outputs, s0.outputs)
    assertEquals(effects, Seq.empty)
    assert(!effects.contains(ShellEffect.ClearKeyboardFocus))
  }

  test("no output: handled, no effects, state unchanged") {
    val (s1, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_u), Modifiers.Super, Pressed)))
    assert(handled)
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1, CompositorState.empty)
  }

  test("while locked, focus effects do not clear urgency") {
    val (s0, a, _, _) = three
    val s1 = activate(s0, a)._1.copy(locked = true)
    val s2 = UrgencyHandler.clearFocused(s1, Chunk(ShellEffect.SetKeyboardFocus(a)))
    assert(urgent(s2, a))
  }

  test("help: Super+U has an entry") {
    assertEquals(KeyBindingMap.default.help.count(_.chord == "Super+U"), 1)
  }
