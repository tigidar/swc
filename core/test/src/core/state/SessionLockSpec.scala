package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.geometry.Vec2
import core.windows.WindowId
import core.geometry.Rect
import core.output.OutputId

/**
 * ext-session-lock-v1. While `locked`, input goes only to the lock
 * client: every keybinding except the media keys (and the VT switch) is a
 * `Passthrough`, the pointer never focuses a window, and the window-focus
 * effects other handlers emit are dropped by the shell
 * ([[SessionLockHandler.allowedWhileLocked]]). A lock client that dies
 * without `unlock` leaves the session locked; a new lock is accepted then.
 */
class SessionLockSpec extends FunSuite, StateHarness:

  private val kid = KeyboardId("kbd-1")

  private def oneWindow: (CompositorState, WindowId) =
    val (s1, _, id) = run(stateWithOutput)(WindowHandler.createWindow(Some("w"), None))
    val (s2, _, _)  = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    (s2, id)

  private def locked(s: CompositorState): CompositorState =
    run(s)(SessionLockHandler.lock)._1

  private def press(sym: Int, mods: Modifiers) =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(sym), mods, 42, 1000L)

  // ── lock / unlock ─────────────────────────────────────────────────────

  test("lock: state locked, SessionLocked emitted, accepted") {
    val (s, effects, accepted) = run(stateWithOutput)(SessionLockHandler.lock)
    assert(accepted)
    assert(s.locked)
    assert(s.lockClientAlive)
    assertEquals(effects.toSeq, Seq(ShellEffect.SessionLocked))
  }

  test("lock closes an open launcher and releases a grab") {
    val s0 = stateWithOutput.copy(
      launcherText = Some("fo"),
      grabState = Some(GrabState.Moving(WindowId(1L), 0, 0, 0, 0)),
      pointerFocus = Some(WindowId(1L))
    )
    val (s, effects, _) = run(s0)(SessionLockHandler.lock)
    assertEquals(s.launcherText, None)
    assertEquals(s.grabState, None)
    assertEquals(s.pointerFocus, None)
    assert(effects.contains(ShellEffect.HideLauncher), effects)
    assert(effects.contains(ShellEffect.SessionLocked), effects)
  }

  test("a second lock while the lock client lives is rejected") {
    val s1 = locked(stateWithOutput)
    val (s2, effects, accepted) = run(s1)(SessionLockHandler.lock)
    assert(!accepted)
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s2, s1)
  }

  test("lock client gone without unlock: stays locked") {
    val (s, effects, _) = run(locked(stateWithOutput))(SessionLockHandler.lockClientGone)
    assert(s.locked)
    assert(!s.lockClientAlive)
    assertEquals(effects.toSeq, Seq.empty)
  }

  test("after the lock client died a new lock is accepted") {
    val (s1, _, _) = run(locked(stateWithOutput))(SessionLockHandler.lockClientGone)
    val (s2, _, accepted) = run(s1)(SessionLockHandler.lock)
    assert(accepted)
    assert(s2.locked && s2.lockClientAlive)
  }

  test("unlock restores the previous keyboard focus") {
    val (s0, id) = oneWindow
    val (s, effects, _) = run(locked(s0))(SessionLockHandler.unlock)
    assert(!s.locked)
    assert(!s.lockClientAlive)
    assertEquals(effects.toSeq, Seq(ShellEffect.SessionUnlocked, ShellEffect.SetKeyboardFocus(id)))
  }

  test("unlock while unlocked is a no-op") {
    val (s0, _) = oneWindow
    val (s, effects, _) = run(s0)(SessionLockHandler.unlock)
    assertEquals(s, s0)
    assertEquals(effects.toSeq, Seq.empty)
  }

  // ── key gating ────────────────────────────────────────────────────────

  test("keyAction: only media keys and VT switches survive a lock") {
    assertEquals(SessionLockHandler.keyAction(VolumeUp), VolumeUp)
    assertEquals(SessionLockHandler.keyAction(BrightnessDown), BrightnessDown)
    assertEquals(SessionLockHandler.keyAction(SwitchVt(2)), SwitchVt(2))
    for a <- List(SpawnTerminal, ExitCompositor, CloseFocused, OpenLauncher, Screenshot, LockScreen,
                  ShowKeybindings, SwitchWorkspace(2), FocusOutput(0), GammaUp, ToggleFloating, TogglePanel) do
      assertEquals(SessionLockHandler.keyAction(a), Passthrough, a)
  }

  test("every bound chord except the media keys is Passthrough while locked") {
    val (s0, _) = oneWindow
    val s = locked(s0)
    for (chord, action) <- cfg.keyBindings.bindings do
      val (_, effects, handled) = run(s)(
        KeyActionHandler.handleKey(KeyEvent(chord.keysym, chord.modifiers, Pressed)))
      action match
        case _: MediaAction => assert(handled, chord)
        case _              =>
          assert(!handled, chord)
          assertEquals(effects.toSeq, Seq.empty, chord)
  }

  test("Super+Shift+Q while locked goes to the lock surface, not exit") {
    val s = locked(stateWithOutput)
    val (_, effects, _) = run(s)(InputHandler.handle(press(0x0071, Modifiers.Super | Modifiers.Shift)))
    assert(!effects.contains(ShellEffect.TerminateDisplay), effects)
    assert(effects.contains(ShellEffect.ForwardKeyToClient(kid, 1000L, 42, true)), effects)
  }

  test("a media key still works while locked") {
    val s = locked(stateWithOutput)
    val (_, effects, _) = run(s)(InputHandler.handle(press(0x1008ff13, Modifiers.None)))
    assert(effects.exists {
      case ShellEffect.SpawnProcess(args) => args.headOption.contains("wpctl")
      case _                              => false
    }, effects)
  }

  // ── pointer gating ────────────────────────────────────────────────────

  test("pointer motion while locked goes to the lock surfaces, never a window") {
    val (s0, id) = oneWindow
    val s = locked(s0)
    val (s1, effects, _) = run(s)(InputHandler.handle(
      InputEvent.PointerMoved(10.0, 20.0, 5L, Focus(id, Vec2(1.0, 2.0)))))
    assertEquals(effects.toSeq, Seq(ShellEffect.LockPointerMotion(5L)))
    assertEquals(s1.pointerFocus, None)
    assertEquals((s1.cursorX, s1.cursorY), (10.0, 20.0))
  }

  test("a click on a window while locked does not focus it") {
    val (s0, id) = oneWindow
    val s = locked(s0)
    val (_, effects, _) = run(s)(InputHandler.handle(
      InputEvent.PointerButton(0x110, true, 5L, 1.0, 1.0, Focus(id, Vec2(1.0, 1.0)))))
    // Only forwarded, to the lock surface under the pointer.
    assertEquals(effects.toSeq, Seq(ShellEffect.ForwardPointerButton(5L, 0x110, true)))
  }

  // ── shell-side effect filter ──────────────────────────────────────────

  test("allowedWhileLocked drops window focus, keeps lock and key forwarding") {
    import ShellEffect.*
    val dropped = List(SetKeyboardFocus(WindowId(1L)), ClearKeyboardFocus,
      PointerEnter(WindowId(1L), 0, 0), PointerMotion(1L, 0, 0), ClearPointerFocus, ShowLauncher)
    val kept = List(SessionLocked, SessionUnlocked, LockPointerMotion(1L),
      ForwardKeyToClient(kid, 1L, 1, true), Retile, SpawnProcess(List("wpctl")))
    dropped.foreach(e => assert(!SessionLockHandler.allowedWhileLocked(e), e))
    kept.foreach(e => assert(SessionLockHandler.allowedWhileLocked(e), e))
  }

  test("a window mapped while locked: its focus effect is dropped by the filter") {
    val s = locked(stateWithOutput)
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some("w"), None))
    val (s2, effects, _) = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    assert(s2.locked)
    assert(!effects.filter(SessionLockHandler.allowedWhileLocked).exists {
      case ShellEffect.SetKeyboardFocus(_) => true
      case _                               => false
    }, effects)
  }

  // ── covers ────────────────────────────────────────────────────────────

  test("covers: every output while locked, none unlocked") {
    assertEquals(SessionLockHandler.covers(stateWithOutput), Map.empty)
    assertEquals(SessionLockHandler.covers(locked(stateWithOutput)), Map(out1 -> Rect(0, 0, 1920, 1080)))
  }

  test("an output added while locked is covered at once") {
    val out2 = OutputId("DP-2")
    val (s, _, _) = run(locked(stateWithOutput))(OutputHandler.addOutput(out2, 2560, 1440, 1920, 0))
    assertEquals(SessionLockHandler.covers(s),
      Map(out1 -> Rect(0, 0, 1920, 1080), out2 -> Rect(1920, 0, 2560, 1440)))
  }

  test("an output removed while locked loses its cover") {
    val out2 = OutputId("DP-2")
    val (s1, _, _) = run(locked(stateWithOutput))(OutputHandler.addOutput(out2, 2560, 1440, 1920, 0))
    val (s2, _, _) = run(s1)(OutputHandler.removeOutput(out1))
    assertEquals(SessionLockHandler.covers(s2).keySet, Set(out2))
  }

  test("unlock removes every cover") {
    val (s, _, _) = run(locked(stateWithOutput))(SessionLockHandler.unlock)
    assertEquals(SessionLockHandler.covers(s), Map.empty)
  }

