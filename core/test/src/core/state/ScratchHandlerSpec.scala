package core.state

import munit.FunSuite
import kyo.*
import core.chat.{ChatLine, ChatRole}
import core.input.*
import core.output.WorkspaceId
import core.windows.WindowId
import core.geometry.Vec2

/** The agent view's scratch slot, pure side. */
class ScratchHandlerSpec extends FunSuite with StateHarness:

  private val pid   = 4242
  private val other = 7

  private def mapped(s: CompositorState, appId: Option[String] = None, clientPid: Option[Int] = None) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(None, appId))
    val (s2, e, _)  = run(s1)(InputHandler.handle(InputEvent.WindowMapped(id, out1, None, appId, clientPid)))
    (s2, e.toSeq, id)

  private def withClaimant: CompositorState =
    run(stateWithOutput)(InputHandler.handle(InputEvent.ScratchClaimant(pid)))._1

  /** One tiled window (focused) and the agent window parked in the slot. */
  private def parked: (CompositorState, WindowId, WindowId) =
    val (s1, _, tiled) = mapped(withClaimant)
    val (s2, _, agent) = mapped(s1, Some("agentica"), Some(pid))
    (s2, tiled, agent)

  private def shown: (CompositorState, WindowId, WindowId) =
    val (s, tiled, agent) = parked
    (run(s)(ScratchHandler.toggle)._1, tiled, agent)

  private def warnings(effects: Seq[ShellEffect]) =
    effects.collect { case w: ShellEffect.Warning => w }

  // ── Binding ──────────────────────────────────────────────────────────

  test("Super+A dispatches ToggleAgent and is in the help") {
    val ev = KeyEvent(KeySym(0x0061), Modifiers.Super, Pressed)
    assertEquals(cfg.keyBindings.dispatch(ev), ToggleAgent: Action)
    assert(cfg.keyBindings.help.contains(HelpEntry("GENERAL", "Super+A", "Agent view")), cfg.keyBindings.help.filter(_.group == "GENERAL").toString)
  }

  test("the key runs the toggle") {
    val (s, _, agent) = parked
    val press = InputEvent.KeyPress(KeyboardId("kb"), KeySym(0x0061), KeySym(0x0061), Modifiers.Super, 38, 1L)
    val (s1, e1, _) = run(s)(InputHandler.handleKey(press, Some(LauncherInput.Character('a'))))
    assert(s1.scratch.shown)
    assert(e1.toSeq.contains(ShellEffect.ShowScratch(agent, out1)))
    assert(!e1.toSeq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]))
  }

  // ── Toggle ───────────────────────────────────────────────────────────

  test("hidden with a window: shows on the focused output, focuses it, remembers the focus") {
    val (s, tiled, agent) = parked
    val (s1, e1, _) = run(s)(ScratchHandler.toggle)
    assertEquals(s1.scratch, ScratchSlot(Some(agent), true, Some(tiled), Some(pid)))
    assertEquals(e1.toSeq, Seq(ShellEffect.ShowScratch(agent, out1), ShellEffect.SetKeyboardFocus(agent)))
  }

  test("the workspace's focus model does not see the view") {
    val (s, tiled, _) = shown
    assertEquals(s.activeFocusModel.focused, Some(tiled))
  }

  test("shown: hides and restores the focus") {
    val (s, tiled, agent) = shown
    val (s1, e1, _) = run(s)(ScratchHandler.toggle)
    assertEquals(s1.scratch, ScratchSlot(Some(agent), false, None, Some(pid)))
    assertEquals(e1.toSeq, Seq(ShellEffect.HideScratch(agent), ShellEffect.SetKeyboardFocus(tiled)))
  }

  test("hide with nothing to restore clears the keyboard") {
    val (s1, _, agent) = mapped(withClaimant, Some("agentica"), Some(pid))
    val (s2, _, _) = run(s1)(ScratchHandler.toggle)
    assertEquals(s2.scratch.restoreFocus, None)
    val (_, e, _) = run(s2)(ScratchHandler.toggle)
    assertEquals(e.toSeq, Seq(ShellEffect.HideScratch(agent), ShellEffect.ClearKeyboardFocus))
  }

  test("hide after the remembered window closed: the focus model decides") {
    val (s, tiled, agent) = shown
    val (s1, _, second)   = mapped(s)
    val (s2, _, _) = run(s1)(InputHandler.handle(InputEvent.WindowDestroyed(tiled)))
    val (_, e, _)  = run(s2)(ScratchHandler.toggle)
    assertEquals(e.toSeq, Seq(ShellEffect.HideScratch(agent), ShellEffect.SetKeyboardFocus(second)))
  }

  test("hide after focus moved within the workspace: the remembered window, and the model follows") {
    val (s, tiled, agent) = shown
    val (s1, _, second)   = mapped(s)
    assertEquals(s1.activeFocusModel.focused, Some(second))
    val (s2, e, _) = run(s1)(ScratchHandler.toggle)
    assertEquals(e.toSeq, Seq(ShellEffect.HideScratch(agent), ShellEffect.SetKeyboardFocus(tiled)))
    assertEquals(s2.activeFocusModel.focused, Some(tiled))
  }

  test("hide after a workspace switch: focus stays on the workspace in view") {
    val (s, _, agent) = shown
    val (s1, _, _) = run(s)(WorkspaceHandler.switchWorkspace(WorkspaceId(2)))
    val (_, e, _)  = run(s1)(ScratchHandler.toggle)
    assertEquals(e.toSeq, Seq(ShellEffect.HideScratch(agent), ShellEffect.ClearKeyboardFocus))
  }

  test("no focused output: the slot stays hidden") {
    val (s, _, _) = parked
    val (s1, e1, _) = run(s.copy(focusedOutput = None))(ScratchHandler.toggle)
    assert(!s1.scratch.shown)
    assert(e1.isEmpty)
  }

  test("show closes an open launcher and an open overlay") {
    val (s, _, agent) = parked
    val (s1, e1, _) = run(s.copy(launcherText = Some("fo")))(ScratchHandler.toggle)
    assertEquals(s1.launcherText, None)
    assert(e1.toSeq.contains(ShellEffect.HideLauncher))
    val (s2, _, _)  = run(s)(ChatHandler.openChat)
    val (s3, e3, _) = run(s2)(ScratchHandler.toggle)
    assert(!s3.chat.open)
    assert(e3.toSeq.contains(ShellEffect.HideChat))
    assert(e3.toSeq.contains(ShellEffect.ShowScratch(agent, out1)))
  }

  // ── Empty slot ───────────────────────────────────────────────────────

  test("empty: the overlay with the fixed line") {
    val (s1, e1, _) = run(stateWithOutput)(ScratchHandler.toggle)
    assert(s1.chat.open)
    assertEquals(s1.chat.transcript, Vector(ChatLine(ChatRole.Error, "Agentic workflow is not enabled")))
    assertEquals(e1.toSeq, Seq(ShellEffect.ShowChat))
  }

  test("empty, overlay open: closes, and a reopen does not stack the line") {
    val (s1, _, _)  = run(stateWithOutput)(ScratchHandler.toggle)
    val (s2, e2, _) = run(s1)(ScratchHandler.toggle)
    assert(!s2.chat.open)
    assertEquals(e2.toSeq, Seq(ShellEffect.HideChat))
    val (s3, _, _) = run(s2)(ScratchHandler.toggle)
    assert(s3.chat.open)
    assertEquals(s3.chat.transcript.length, 1)
  }

  // ── Lock ─────────────────────────────────────────────────────────────

  test("locked: the toggle is a no-op in every slot state") {
    val (hidden, _, _) = parked
    Seq(stateWithOutput, hidden).foreach { s =>
      val (s1, e1, _) = run(s.copy(locked = true))(ScratchHandler.toggle)
      assertEquals(s1.scratch, s.scratch)
      assert(!s1.chat.open)
      assert(e1.isEmpty)
    }
  }

  test("locked: the chord goes to the lock surface") {
    assertEquals(SessionLockHandler.keyAction(ToggleAgent), Passthrough: Action)
    val (s, _, _) = parked
    val press = InputEvent.KeyPress(KeyboardId("kb"), KeySym(0x0061), KeySym(0x0061), Modifiers.Super, 38, 1L)
    val (s1, e1, _) = run(s.copy(locked = true))(InputHandler.handleKey(press, None))
    assert(!s1.scratch.shown)
    assert(e1.toSeq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]))
  }

  test("a lock while shown hides the view; unlock leaves it hidden, focus from the model") {
    val (s, tiled, agent) = shown
    val (s1, e1, _) = run(s)(SessionLockHandler.lock)
    assert(s1.locked)
    assert(!s1.scratch.shown)
    assertEquals(s1.scratch.window, Some(agent))
    assert(e1.toSeq.contains(ShellEffect.HideScratch(agent)))
    val (s2, e2, _) = run(s1)(SessionLockHandler.unlock)
    assert(!s2.scratch.shown)
    assert(e2.toSeq.contains(ShellEffect.SetKeyboardFocus(tiled)))
    assert(!e2.toSeq.exists(_.isInstanceOf[ShellEffect.ShowScratch]))
  }

  test("a lock while hidden does not touch the slot") {
    val (s, _, _) = parked
    val (s1, e1, _) = run(s)(SessionLockHandler.lock)
    assertEquals(s1.scratch, s.scratch)
    assert(!e1.toSeq.exists(_.isInstanceOf[ShellEffect.HideScratch]))
  }

  // ── The lock cue ─────────────────────────────────────────────────────

  private def cues(effects: Seq[ShellEffect]) = effects.collect { case c: ShellEffect.LockCue => c }

  test("a lock cues the claimant once, the view shown or hidden") {
    for (s, _, _) <- Seq(shown, parked) do
      val (_, e, accepted) = run(s)(SessionLockHandler.lock)
      assert(accepted)
      assertEquals(cues(e.toSeq), Seq(ShellEffect.LockCue(pid)))
  }

  test("a toggle never cues, either way") {
    val (s, _, _) = parked
    val (s1, e1, _) = run(s)(ScratchHandler.toggle)
    val (_, e2, _)  = run(s1)(ScratchHandler.toggle)
    assertEquals(cues(e1.toSeq ++ e2.toSeq), Seq.empty)
  }

  test("no window in the slot, or no live claimant: no cue (the pid may be reused)") {
    assertEquals(cues(run(withClaimant)(SessionLockHandler.lock)._2.toSeq), Seq.empty)
    val (s, _, _) = parked
    val reaped = run(s)(InputHandler.handle(InputEvent.ScratchClaimant(0)))._1
    assertEquals(cues(run(reaped)(SessionLockHandler.lock)._2.toSeq), Seq.empty)
  }

  test("a refused second lock does not cue again; the shell runs the cue while locked") {
    val (s, _, _) = parked
    val (s1, _, _) = run(s)(SessionLockHandler.lock)
    val (_, e2, accepted) = run(s1)(SessionLockHandler.lock)
    assert(!accepted)
    assertEquals(cues(e2.toSeq), Seq.empty)
    assert(SessionLockHandler.allowedWhileLocked(ShellEffect.LockCue(pid)))
  }

  test("the shell does not run a show while locked; a hide it does") {
    val id = WindowId(1L)
    assert(!SessionLockHandler.allowedWhileLocked(ShellEffect.ShowScratch(id, out1)))
    assert(SessionLockHandler.allowedWhileLocked(ShellEffect.HideScratch(id)))
  }

  // ── Window gone ──────────────────────────────────────────────────────

  test("the window unmaps while shown: slot cleared, focus restored, claimant kept") {
    val (s, tiled, agent) = shown
    val (s1, e1, _) = run(s)(InputHandler.handle(InputEvent.WindowUnmapped(agent)))
    assertEquals(s1.scratch, ScratchSlot(None, false, None, Some(pid)))
    assertEquals(e1.toSeq, Seq(ShellEffect.HideScratch(agent), ShellEffect.SetKeyboardFocus(tiled)))
  }

  test("the window is destroyed while shown: slot cleared, focus restored") {
    val (s, tiled, agent) = shown
    val (s1, e1, _) = run(s)(InputHandler.handle(InputEvent.WindowDestroyed(agent)))
    assertEquals(s1.scratch.window, None)
    assert(e1.toSeq.contains(ShellEffect.SetKeyboardFocus(tiled)))
  }

  test("the window unmaps while hidden: slot cleared, focus not touched") {
    val (s, _, agent) = parked
    val (s1, e1, _) = run(s)(InputHandler.handle(InputEvent.WindowUnmapped(agent)))
    assertEquals(s1.scratch.window, None)
    assert(e1.isEmpty)
  }

  test("the same client maps again after an unmap: back in the slot") {
    val (s, _, agent) = parked
    val (s1, _, _) = run(s)(InputHandler.handle(InputEvent.WindowUnmapped(agent)))
    val (s2, e2, _) = run(s1)(InputHandler.handle(InputEvent.WindowMapped(agent, out1, None, Some("agentica"), Some(pid))))
    assertEquals(s2.scratch.window, Some(agent))
    assertEquals(e2.toSeq, Seq(ShellEffect.HideScratch(agent)))
  }

  test("after an unmap the toggle shows the fallback line") {
    val (s, _, agent) = shown
    val (s1, _, _) = run(s)(InputHandler.handle(InputEvent.WindowUnmapped(agent)))
    val (s2, e2, _) = run(s1)(ScratchHandler.toggle)
    assert(s2.chat.open)
    assertEquals(e2.toSeq, Seq(ShellEffect.ShowChat))
  }

  // ── Claim ────────────────────────────────────────────────────────────

  test("the claimant's window enters the slot and joins no workspace") {
    val (s, e, id) = mapped(withClaimant, Some("agentica"), Some(pid))
    assertEquals(s.scratch.window, Some(id))
    assert(!s.scratch.shown)
    assertEquals(s.findWindow(id), None)
    assertEquals(e, Seq(ShellEffect.HideScratch(id)))
  }

  test("the claim is by pid, not by app_id") {
    val (s, _, id) = mapped(withClaimant, Some("anything"), Some(pid))
    assertEquals(s.scratch.window, Some(id))
  }

  test("a second claimant while occupied tiles, with a warning") {
    val (s, _, agent) = parked
    val (s1, e1, id) = mapped(s, Some("agentica"), Some(pid))
    assertEquals(s1.scratch.window, Some(agent))
    assert(s1.findWindow(id).isDefined)
    assertEquals(warnings(e1).length, 1)
    assert(e1.contains(ShellEffect.SetKeyboardFocus(id)))
  }

  test("app_id agentica from another pid tiles, with a warning") {
    val (s, e, id) = mapped(withClaimant, Some("agentica"), Some(other))
    assertEquals(s.scratch.window, None)
    assert(s.findWindow(id).isDefined)
    assertEquals(warnings(e).length, 1)
    assert(e.contains(ShellEffect.SetKeyboardFocus(id)))
  }

  test("another app_id from another pid tiles without a warning") {
    val (s, e, id) = mapped(withClaimant, Some("foot"), Some(other))
    assertEquals(s.scratch.window, None)
    assert(s.findWindow(id).isDefined)
    assertEquals(warnings(e), Seq.empty)
  }

  test("no claimant and no pid never matches") {
    val (s, e, id) = mapped(stateWithOutput, Some("agentica"), None)
    assertEquals(s.scratch.window, None)
    assert(s.findWindow(id).isDefined)
    assertEquals(warnings(e).length, 1)
  }

  test("a claimant set, a window with no pid: tiles") {
    val (s, _, id) = mapped(withClaimant)
    assertEquals(s.scratch.window, None)
    assert(s.findWindow(id).isDefined)
  }

  test("a window a workspace already holds stays there when it maps again") {
    val (s, _, id) = mapped(stateWithOutput, Some("foot"), Some(pid))
    val (s1, _, _) = run(s)(InputHandler.handle(InputEvent.WindowUnmapped(id)))
    val (s2, _, _) = run(s1)(InputHandler.handle(InputEvent.ScratchClaimant(pid)))
    val (s3, _, _) = run(s2)(InputHandler.handle(InputEvent.WindowMapped(id, out1, None, Some("foot"), Some(pid))))
    assertEquals(s3.scratch.window, None)
    assert(s3.findWindow(id).isDefined)
  }

  test("the slot's window is not cycled and not in the active list") {
    val (s, tiled, agent) = parked
    assertEquals(s.activeWindowList.get(agent), None)
    val (s1, _, _) = run(s)(WindowActions.cycleFocus(1))
    assertEquals(s1.activeFocusModel.focused, Some(tiled))
  }

  private val elsewhere = WindowId(999L)

  test("shown, the keyboard stays with the view: focus elsewhere and a clear are not executed") {
    val (s, _, agent) = shown
    assert(ScratchHandler.allowedWhileShown(s, ShellEffect.SetKeyboardFocus(agent)))
    assert(!ScratchHandler.allowedWhileShown(s, ShellEffect.SetKeyboardFocus(elsewhere)))
    assert(!ScratchHandler.allowedWhileShown(s, ShellEffect.ClearKeyboardFocus))
    assert(ScratchHandler.allowedWhileShown(s, ShellEffect.RetileOutput(out1)))
  }

  test("parked or empty, every focus effect is executed") {
    val (s, _, _) = parked
    assert(ScratchHandler.allowedWhileShown(s, ShellEffect.SetKeyboardFocus(elsewhere)))
    assert(ScratchHandler.allowedWhileShown(s, ShellEffect.ClearKeyboardFocus))
    assert(ScratchHandler.allowedWhileShown(withClaimant, ShellEffect.ClearKeyboardFocus))
  }

  test("a window mapped while shown keeps the model current; the hide restores the first focus") {
    val (s, tiled, agent) = shown
    val (s2, e, late) = mapped(s)
    val focus = e.collect { case f: ShellEffect.SetKeyboardFocus => f }
    assert(focus.nonEmpty, "the map still emits its focus")
    assert(focus.forall(f => !ScratchHandler.allowedWhileShown(s2, f)), "the shell does not execute it")
    assertEquals(s2.activeFocusModel.focused, Some(late))
    val (s3, hidden, _) = run(s2)(ScratchHandler.toggle)
    assert(hidden.toSeq.contains(ShellEffect.HideScratch(agent)))
    assert(hidden.toSeq.contains(ShellEffect.SetKeyboardFocus(tiled)))
    assert(hidden.toSeq.forall(ScratchHandler.allowedWhileShown(s3, _)))
  }

  test("the hide's own effects pass the gate") {
    val (s, _, _) = shown
    val (s2, e, _) = run(s)(ScratchHandler.toggle)
    assert(e.toSeq.forall(ScratchHandler.allowedWhileShown(s2, _)))
  }

  test("close-focused under the shown view does not reach the hidden window; parked, it does") {
    val (p, tiled, _) = parked
    assert(ScratchHandler.allowedWhileShown(p, ShellEffect.CloseWindow(tiled)))
    val (s, hiddenTile, agent) = shown
    assert(!ScratchHandler.allowedWhileShown(s, ShellEffect.CloseWindow(hiddenTile)))
    assert(ScratchHandler.allowedWhileShown(s, ShellEffect.CloseWindow(agent)))
  }

  // ── Chords while the view is shown ──────────────────────────────────

  test("ToggleAgent is unchanged — Super+A still hides") {
    val (s, tiled, agent) = shown
    val (s1, e1, handled) = run(s)(KeyActionHandler.perform(ToggleAgent))
    assert(handled)
    assert(!s1.scratch.shown)
    assertEquals(e1.toSeq, Seq(ShellEffect.HideScratch(agent), ShellEffect.SetKeyboardFocus(tiled)))
  }

  test("a workspace switch hides the view, then switches") {
    val (s, tiled, agent) = shown
    val (s1, e1, handled) = run(s)(KeyActionHandler.perform(SwitchWorkspace(2)))
    assert(handled)
    assert(!s1.scratch.shown)
    assertEquals(s1.outputs(out1).activeWorkspace, WorkspaceId(2))
    assertEquals(e1.toSeq.take(2), Seq(ShellEffect.HideScratch(agent), ShellEffect.SetKeyboardFocus(tiled)))
  }

  test("output focus hides the view, then focuses the other output") {
    val (s0, _, agent) = shown
    val out2 = core.output.OutputId("DP-1")
    val (s1, _, _) = run(s0)(OutputHandler.addOutput(out2, 1920, 1080, 1920, 0))
    val (s2, e2, handled) = run(s1)(KeyActionHandler.perform(FocusOutput(1)))
    assert(handled)
    assert(!s2.scratch.shown)
    assertEquals(s2.focusedOutput, Some(out2))
    assert(e2.toSeq.contains(ShellEffect.HideScratch(agent)))
  }

  test("a spawn hides the view, then spawns") {
    val (s, tiled, agent) = shown
    val (s1, e1, handled) = run(s)(KeyActionHandler.perform(SpawnTerminal))
    assert(handled)
    assert(!s1.scratch.shown)
    assertEquals(e1.toSeq, Seq(
      ShellEffect.HideScratch(agent), ShellEffect.SetKeyboardFocus(tiled), ShellEffect.SpawnProcess(List(cfg.terminalCmd))
    ))
  }

  test("a model focus/move/layout/close chord under the view is not executed") {
    val (s, _, _) = shown
    Seq(FocusNext: Action, MoveToWorkspace(2), CloseFocused, ToggleFloating, NextLayout, IncreaseMasterRatio).foreach { action =>
      val (s1, e1, handled) = run(s)(KeyActionHandler.perform(action))
      assert(handled, action.toString)
      assertEquals(s1, s, action.toString)
      assert(e1.isEmpty, s"$action: ${e1.toSeq}")
    }
  }

  test("a session chord is unchanged — no hide, same effect as hidden") {
    val (s, _, _) = shown
    val (s1, e1, handled) = run(s)(KeyActionHandler.perform(Screenshot))
    assert(handled)
    assert(s1.scratch.shown)
    assertEquals(e1.toSeq, Seq(ShellEffect.SpawnProcess(core.output.Grim.screenshot(out1))))
  }

  test("Choice — ShowKeybindings and MoveToWorkspaceAndFollow hide first too") {
    val (s, tiled, agent) = shown
    val (s1, e1, h1) = run(s)(KeyActionHandler.perform(ShowKeybindings))
    assert(h1)
    assert(!s1.scratch.shown)
    assertEquals(e1.toSeq.head, ShellEffect.HideScratch(agent))

    val (s2, e2, h2) = run(s)(KeyActionHandler.perform(MoveToWorkspaceAndFollow(2)))
    assert(h2)
    assert(!s2.scratch.shown)
    assertEquals(e2.toSeq.head, ShellEffect.HideScratch(agent))
  }

  test("hidden, every chord runs exactly as before (no guard applied)") {
    val (s, _, _) = parked
    val (s1, e1, handled) = run(s)(KeyActionHandler.perform(FocusNext))
    assert(handled)
    assertEquals(s1.activeFocusModel.focused, s.activeFocusModel.focused)
    assert(e1.isEmpty)
  }

  // ── The pointer while the view is shown ────────────────────────────

  private def motion(focus: PointerFocus) = InputEvent.PointerMoved(300.0, 400.0, 5L, focus)
  private def press(focus: PointerFocus) =
    InputEvent.PointerButton(MouseBinding.BtnLeft, true, 6L, 300.0, 400.0, focus)

  /** The same state with the view hidden but nothing else changed: "as hidden". */
  private def asHidden(s: CompositorState) = s.copy(scratch = s.scratch.copy(shown = false))

  test("shown, a motion onto another window enters nothing; a held focus is cleared once") {
    val (s, tiled, _) = shown
    val held = s.copy(pointerFocus = Some(tiled))
    val (s1, e1, _) = run(held)(InputHandler.handle(motion(Focus(tiled, Vec2(3.0, 4.0)))))
    assertEquals(e1.toSeq, Seq(ShellEffect.ClearPointerFocus))
    assertEquals((s1.cursorX, s1.cursorY, s1.pointerFocus), (300.0, 400.0, None))

    val (s2, e2, _) = run(s1)(InputHandler.handle(motion(Focus(tiled, Vec2(5.0, 6.0)))))
    assert(e2.isEmpty, e2.toSeq.toString)
    assertEquals(s2.pointerFocus, None)
    assert(s2.scratch.shown)
  }

  test("shown, a motion over the view or a layer surface is as hidden") {
    val (s, _, agent) = shown
    Seq(Focus(agent, Vec2(1.0, 2.0)): PointerFocus, SurfaceFocus(Vec2(1.0, 2.0))).foreach { f =>
      val (s1, e1, _) = run(s)(InputHandler.handle(motion(f)))
      val (h1, he, _) = run(asHidden(s))(InputHandler.handle(motion(f)))
      assertEquals(e1.toSeq, he.toSeq, f.toString)
      assertEquals(asHidden(s1), h1, f.toString)
    }
  }

  test("shown, a press on another window hides the view first, then is handled as hidden") {
    val (s, tiled, agent) = shown
    val (hidden, hideEffects, _) = run(s)(ScratchHandler.toggle)
    assertEquals(hideEffects.toSeq, Seq(ShellEffect.HideScratch(agent), ShellEffect.SetKeyboardFocus(tiled)))
    val (h1, he, _) = run(hidden)(InputHandler.handle(press(Focus(tiled, Vec2(3.0, 4.0)))))
    val (s1, e1, _) = run(s)(InputHandler.handle(press(Focus(tiled, Vec2(3.0, 4.0)))))
    assert(!s1.scratch.shown)
    assertEquals(e1.toSeq, hideEffects.toSeq ++ he.toSeq)
    assert(e1.toSeq.contains(ShellEffect.ForwardPointerButton(6L, MouseBinding.BtnLeft, true)))
    assertEquals(s1, h1)
  }

  test("shown, a press on the view and a release anywhere are as hidden") {
    val (s, tiled, agent) = shown
    val release = InputEvent.PointerButton(MouseBinding.BtnLeft, false, 7L, 1.0, 1.0, Focus(tiled, Vec2(0.0, 0.0)))
    Seq(press(Focus(agent, Vec2(1.0, 1.0))), release).foreach { ev =>
      val (s1, e1, _) = run(s)(InputHandler.handle(ev))
      val (h1, he, _) = run(asHidden(s))(InputHandler.handle(ev))
      assert(s1.scratch.shown, ev.toString)
      assertEquals(e1.toSeq, he.toSeq, ev.toString)
      assertEquals(asHidden(s1), h1, ev.toString)
    }
  }

  test("locked, the lock path is unchanged while shown") {
    val (s, tiled, _) = shown
    val locked = s.copy(locked = true)
    val (_, e1, _) = run(locked)(InputHandler.handle(motion(Focus(tiled, Vec2(0.0, 0.0)))))
    assertEquals(e1.toSeq, Seq(ShellEffect.LockPointerMotion(5L)))
    val (s2, e2, _) = run(locked)(InputHandler.handle(press(Focus(tiled, Vec2(0.0, 0.0)))))
    assert(s2.scratch.shown)
    assertEquals(e2.toSeq, Seq(ShellEffect.ForwardPointerButton(6L, MouseBinding.BtnLeft, true)))
  }
