package core.ipc

import munit.FunSuite
import core.windows.WindowId
import core.state.{CompositorConfig, CompositorState, ScratchSlot, ShellEffect, EventHandler, WindowHandler, OutputHandler}
import core.output.{OutputId, WorkspaceId}
import kyo.Abort
import swc.ipc.*

// ── IpcDispatch unit tests (the IpcCodec tests live in swc-ipc) ───────────

class IpcSpec extends FunSuite:

  // ── IpcDispatch tests (via EventHandler.run) ─────────────────────────────

  private val cfg = CompositorConfig.default
  private val out1 = OutputId("HDMI-A-1")

  /** State with one output, ready for dispatch tests. */
  private def stateWithOutput: CompositorState =
    val (s, _, _) = EventHandler.run(cfg, CompositorState.empty)(
      OutputHandler.addOutput(out1, 1920, 1080, 0, 0)
    )
    s

  /** State with one output and a mapped window (focused). */
  private def stateWithWindow: (CompositorState, WindowId) =
    val s0 = stateWithOutput
    val (s1, _, id) = EventHandler.run(cfg, s0)(WindowHandler.createWindow(Some("w"), None))
    val (s2, _, _) = EventHandler.run(cfg, s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    (s2, id)

  private def dispatch(cmd: IpcCommand, state: CompositorState) =
    EventHandler.run(cfg, state)(IpcDispatch.dispatch(cmd))

  test("dispatch(ListWindows) returns WindowsListed(Nil) for empty state") {
    val (_, effects, resp) = dispatch(ListWindows, stateWithOutput)
    assertEquals(resp, WindowsListed(Nil))
    assert(effects.isEmpty)
  }

  test("dispatch(ListWindows) returns WindowsListed with window entries") {
    val (state, id) = stateWithWindow
    val (_, effects, resp) = dispatch(ListWindows, state)
    assert(effects.isEmpty)
    resp match
      case WindowsListed(windows) =>
        assertEquals(windows.size, 1)
        assert(windows.exists(w => w.id == WindowId.value(id) && w.title == "w"))
      case other => fail(s"Expected WindowsListed, got $other")
  }

  // A mapped window whose geometry was never arranged (still the
  // mapWindow literal Rect(0,0,0,0)) reports geometry = None, not (0,0,0,0) —
  // a present-but-wrong rect would look authoritative when it is not.
  test("dispatch(ListWindows) reports geometry = None for a never-arranged window") {
    val (state, _) = stateWithWindow
    val (_, _, resp) = dispatch(ListWindows, state)
    resp match
      case WindowsListed(List(w)) => assertEquals(w.geometry, None)
      case other => fail(s"Expected WindowsListed with one window, got $other")
  }

  test("dispatch(ListWindows) reports geometry = Some(...) once the shell has placed the window") {
    import core.geometry.Rect
    import core.state.WindowHandler
    val (s0, id) = stateWithWindow
    val (s1, _, _) = EventHandler.run(cfg, s0)(WindowHandler.updateGeometry(id, Rect(10, 42, 800, 600)))
    val (_, _, resp) = dispatch(ListWindows, s1)
    resp match
      case WindowsListed(List(w)) => assertEquals(w.geometry, Some(RectInfo(10, 42, 800, 600)))
      case other => fail(s"Expected WindowsListed with one window, got $other")
  }

  test("dispatch(ListWindows) reports the title a client set after the map") {
    import core.input.InputEvent
    import core.state.InputHandler
    val (s0, id) = stateWithWindow
    val (s1, _, _) = EventHandler.run(cfg, s0)(InputHandler.handle(InputEvent.WindowPropsChanged(id, Some("t2"), Some("bro"))))
    val (_, _, resp) = dispatch(ListWindows, s1)
    resp match
      case WindowsListed(List(w)) =>
        assertEquals(w.title, "t2")
        assertEquals(w.appId, "bro")
      case other => fail(s"Expected WindowsListed with one window, got $other")
  }

  test("dispatch(GetFocused) with no focus returns FocusedWindow(None)") {
    val (_, effects, resp) = dispatch(GetFocused, stateWithOutput)
    assertEquals(resp, FocusedWindow(None))
    assert(effects.isEmpty)
  }

  test("dispatch(GetFocused) with focus returns FocusedWindow(Some(id))") {
    val (state, id) = stateWithWindow
    val (_, effects, resp) = dispatch(GetFocused, state)
    assertEquals(resp, FocusedWindow(Some(WindowId.value(id))))
    assert(effects.isEmpty)
  }

  test("dispatch(CloseFocused) with no focus returns Ok, no CloseWindow effect") {
    val (_, effects, resp) = dispatch(CloseFocused, stateWithOutput)
    assertEquals(resp, Ok)
    assert(!effects.toSeq.exists(_.isInstanceOf[ShellEffect.CloseWindow]))
  }

  test("dispatch(CloseFocused) with focus returns Ok and emits CloseWindow") {
    val (state, id) = stateWithWindow
    val (_, effects, resp) = dispatch(CloseFocused, state)
    assertEquals(resp, Ok)
    assert(effects.toSeq.contains(ShellEffect.CloseWindow(id)))
  }

  test("dispatch(Exit) returns Ok and emits TerminateDisplay") {
    val (_, effects, resp) = dispatch(Exit, stateWithOutput)
    assertEquals(resp, Ok)
    assert(effects.toSeq.contains(ShellEffect.TerminateDisplay))
  }

  test("dispatch(Spawn) returns Ok and emits SpawnProcess") {
    val (_, effects, resp) = dispatch(Spawn(List("foot")), stateWithOutput)
    assertEquals(resp, Ok)
    assert(effects.toSeq.contains(ShellEffect.SpawnProcess(List("foot"))))
  }

  // Proves the full live-change chain on the JVM side: command → dispatch →
  // the SetScreenOffTimeout effect the shell turns into setScreenOffTimeout(ms).
  // seconds are converted to ms.
  test("dispatch(SetScreenOffTimeout(600)) returns Ok and emits SetScreenOffTimeout(600000)") {
    val (_, effects, resp) = dispatch(SetScreenOffTimeout(600L), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetScreenOffTimeout(600000L)))
  }

  test("dispatch(SetScreenOffTimeout(0)) emits SetScreenOffTimeout(0) (disable live)") {
    val (_, effects, resp) = dispatch(SetScreenOffTimeout(0L), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetScreenOffTimeout(0L)))
  }

  // Saturating clamp pins — a huge seconds value (overflow risk at
  // `* 1000L`) or a value above MaxTimeoutSeconds (wrap risk at the shell's
  // `ms.toInt`) must clamp, not silently disarm the timer.
  test("dispatch(SetIdleTimeout(600)) returns Ok and emits SetIdleTimeout(600000)") {
    val (_, effects, resp) = dispatch(SetIdleTimeout(600L), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetIdleTimeout(600000L)))
  }

  test("dispatch(SetIdleTimeout(0)) emits SetIdleTimeout(0) (disable live)") {
    val (_, effects, resp) = dispatch(SetIdleTimeout(0L), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetIdleTimeout(0L)))
  }

  test("dispatch(SetIdleTimeout(-1)) clamps to disabled (0)") {
    val (_, effects, resp) = dispatch(SetIdleTimeout(-1L), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetIdleTimeout(0L)))
  }

  test("dispatch(SetIdleTimeout(2147484)) saturates to MaxTimeoutSeconds * 1000") {
    val (_, effects, resp) = dispatch(SetIdleTimeout(2147484L), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetIdleTimeout(2147483000L)))
  }

  test("dispatch(SetIdleTimeout(Long.MaxValue)) saturates, does not overflow negative") {
    val (_, effects, resp) = dispatch(SetIdleTimeout(Long.MaxValue), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetIdleTimeout(2147483000L)))
  }

  test("dispatch(SetIdleTimeout(Long.MinValue)) clamps to disabled (0)") {
    val (_, effects, resp) = dispatch(SetIdleTimeout(Long.MinValue), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetIdleTimeout(0L)))
  }

  test("dispatch(SetScreenOffTimeout(-1)) clamps to disabled (0)") {
    val (_, effects, resp) = dispatch(SetScreenOffTimeout(-1L), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetScreenOffTimeout(0L)))
  }

  test("dispatch(SetScreenOffTimeout(2147484)) saturates to MaxTimeoutSeconds * 1000") {
    val (_, effects, resp) = dispatch(SetScreenOffTimeout(2147484L), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetScreenOffTimeout(2147483000L)))
  }

  test("dispatch(SetScreenOffTimeout(Long.MaxValue)) saturates, does not overflow negative") {
    val (_, effects, resp) = dispatch(SetScreenOffTimeout(Long.MaxValue), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetScreenOffTimeout(2147483000L)))
  }

  test("dispatch(SetScreenOffTimeout(Long.MinValue)) clamps to disabled (0)") {
    val (_, effects, resp) = dispatch(SetScreenOffTimeout(Long.MinValue), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.SetScreenOffTimeout(0L)))
  }

  // Seconds argument, else config screenCycleOffSeconds (default 3 s).
  test("dispatch(ScreenCycle(Some(5))) returns Ok and emits ScreenCycle(5000)") {
    val (s0, _) = stateWithWindow
    val (ns, effects, resp) = dispatch(ScreenCycle(Some(5L)), s0)
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.ScreenCycle(5000L)))
    assertEquals(ns, s0)
  }

  test("dispatch(ScreenCycle(None)) uses the default 3 s") {
    val (_, effects, _) = dispatch(ScreenCycle(None), stateWithOutput)
    assertEquals(effects.toSeq, Seq(ShellEffect.ScreenCycle(3000L)))
  }

  test("dispatch(ScreenCycle(None)) uses config screenCycleOffSeconds") {
    val (_, effects, _) = EventHandler.run(cfg.copy(screenCycleOffSeconds = 7L), stateWithOutput)(
      IpcDispatch.dispatch(ScreenCycle(None)))
    assertEquals(effects.toSeq, Seq(ShellEffect.ScreenCycle(7000L)))
  }

  test("dispatch(ScreenCycle) clamps a negative argument to 0 and keeps screenOff") {
    val off = stateWithOutput.copy(screenOff = true)
    val (ns, effects, _) = dispatch(ScreenCycle(Some(-4L)), off)
    assertEquals(effects.toSeq, Seq(ShellEffect.ScreenCycle(0L)))
    assertEquals(ns.screenOff, true)
  }

  // The seconds argument saturates instead of overflowing Long.
  test("dispatch(ScreenCycle(Some(Long.MaxValue))) saturates to MaxTimeoutSeconds * 1000") {
    val (_, effects, _) = dispatch(ScreenCycle(Some(Long.MaxValue)), stateWithOutput)
    assertEquals(effects.toSeq, Seq(ShellEffect.ScreenCycle(2147483000L)))
  }

  test("dispatch(ScreenCycle(Some(9999999999999999L))) saturates to MaxTimeoutSeconds * 1000") {
    val (_, effects, _) = dispatch(ScreenCycle(Some(9999999999999999L)), stateWithOutput)
    assertEquals(effects.toSeq, Seq(ShellEffect.ScreenCycle(2147483000L)))
  }

  test("dispatch(ScreenCycle(Some(-5))) clamps to 0") {
    val (_, effects, _) = dispatch(ScreenCycle(Some(-5L)), stateWithOutput)
    assertEquals(effects.toSeq, Seq(ShellEffect.ScreenCycle(0L)))
  }

  test("dispatch(LayoutSetMasterRatio) returns Ok and updates workspace config") {
    val (newState, effects, resp) = dispatch(LayoutSetMasterRatio(0.7), stateWithOutput)
    assertEquals(resp, Ok)
    assert(effects.toSeq.exists(_.isInstanceOf[ShellEffect.RetileOutput]))
    assertEqualsDouble(newState.activeTilingConfig.masterRatio, 0.7, 0.001)
  }

  test("dispatch(LayoutSetMasterCount) returns Ok and updates workspace config") {
    val (newState, effects, resp) = dispatch(LayoutSetMasterCount(3), stateWithOutput)
    assertEquals(resp, Ok)
    assert(effects.toSeq.exists(_.isInstanceOf[ShellEffect.RetileOutput]))
    assertEquals(newState.activeTilingConfig.masterCount, 3)
  }

  // ── Output + workspace dispatch ─────────────────────────────────────

  test("dispatch(ListOutputs) returns output info") {
    val (_, _, resp) = dispatch(ListOutputs, stateWithOutput)
    resp match
      case OutputsListed(outs) =>
        assertEquals(outs.size, 1)
        assertEquals(outs.head.name, "HDMI-A-1")
        assertEquals(outs.head.width, 1920)
        assertEquals(outs.head.activeWorkspace, 1)
        assert(outs.head.focused)
        assertEquals(outs.head.usableArea, RectInfo(0, 0, 1920, 1080))
      case other => fail(s"Expected OutputsListed, got $other")
  }

  // usableArea over IPC tracks OutputHandler.updateUsableArea, the
  // same sync-back arrangeAllLayers already does for layer-shell exclusive
  // zones (verified end to end by checks/usable-area-test.sh).
  test("dispatch(ListOutputs) reports a shrunk usableArea after updateUsableArea") {
    import core.geometry.Rect
    val (s1, _, _) = EventHandler.run(cfg, stateWithOutput)(
      OutputHandler.updateUsableArea(out1, Rect(0, 32, 1920, 1048))
    )
    val (_, _, resp) = dispatch(ListOutputs, s1)
    resp match
      case OutputsListed(List(o)) => assertEquals(o.usableArea, RectInfo(0, 32, 1920, 1048))
      case other => fail(s"Expected OutputsListed with one output, got $other")
  }

  test("dispatch(GetFocusedOutput) returns focused output name") {
    val (_, _, resp) = dispatch(GetFocusedOutput, stateWithOutput)
    resp match
      case FocusedOutputResponse(Some(name)) => assertEquals(name, "HDMI-A-1")
      case other => fail(s"Expected FocusedOutputResponse, got $other")
  }

  test("dispatch(SwitchWorkspaceCmd(3)) switches active workspace") {
    val (newState, effects, resp) = dispatch(SwitchWorkspaceCmd(3), stateWithOutput)
    assertEquals(resp, Ok)
    assertEquals(newState.outputs(out1).activeWorkspace, WorkspaceId(3))
  }

  // A client-supplied workspace outside 1-9 is an Err, state untouched.
  test("dispatch(SwitchWorkspaceCmd(n)) outside 1-9 returns Err and leaves the state") {
    for n <- List(0, 10, -1, Int.MinValue, Int.MaxValue) do
      val (newState, effects, resp) = dispatch(SwitchWorkspaceCmd(n), stateWithOutput)
      assertEquals(resp, Err(IpcDispatch.workspaceOutOfRange(n)))
      assertEquals(newState, stateWithOutput)
      assert(effects.isEmpty, effects)
  }

  test("dispatch(MoveToWorkspaceCmd(n)) outside 1-9 returns Err and leaves the state") {
    val (state, _) = stateWithWindow
    for n <- List(0, 10, -1, Int.MinValue, Int.MaxValue) do
      val (newState, effects, resp) = dispatch(MoveToWorkspaceCmd(n), state)
      assertEquals(resp, Err(IpcDispatch.workspaceOutOfRange(n)))
      assertEquals(newState, state)
      assert(effects.isEmpty, effects)
  }

  test("dispatch(SwitchWorkspaceCmd(9)) and MoveToWorkspaceCmd(1) stay Ok") {
    assertEquals(dispatch(SwitchWorkspaceCmd(9), stateWithOutput)._3, Ok)
    assertEquals(dispatch(MoveToWorkspaceCmd(1), stateWithWindow._1)._3, Ok)
  }

  test("dispatch(FocusOutputCmd(0)) returns Ok") {
    val (_, _, resp) = dispatch(FocusOutputCmd(0), stateWithOutput)
    assertEquals(resp, Ok)
  }

  // ── Subscribe ────────────────────────────────────────────────────────

  test("dispatch(Subscribe) returns the same first frame as dispatch(GetStatus)") {
    val (state, _) = stateWithWindow
    val (_, _, subResp)    = dispatch(Subscribe, state)
    val (_, _, statusResp) = dispatch(GetStatus, state)
    assert(subResp.isInstanceOf[StatusResponse])
    assertEquals(subResp, statusResp)
  }

  test("dispatch(Subscribe) emits no effects and does not change state") {
    val (newState, effects, _) = dispatch(Subscribe, stateWithOutput)
    assertEquals(newState, stateWithOutput)
    assert(effects.isEmpty)
  }

  // ── Abort pipeline (parse + dispatch) ─────────────────────────────────────

  test("parse error produces failed result") {
    val (_, effects, result) = EventHandler.runAbort[String, IpcResponse](cfg, stateWithOutput) {
      for
        cmd  <- Abort.get(IpcCodec.parse("not json"))
        resp <- IpcDispatch.dispatch(cmd)
      yield resp
    }
    result match
      case kyo.Result.Success(_) => fail("Expected failure for bad JSON")
      case _ => () // Fail or Panic — both are errors
    assert(effects.isEmpty, "no effects should be emitted on parse failure")
  }

  test("valid command through Abort pipeline produces Success") {
    val (_, effects, result) = EventHandler.runAbort[String, IpcResponse](cfg, stateWithOutput) {
      for
        cmd  <- Abort.get(IpcCodec.parse("""{"cmd":"exit"}"""))
        resp <- IpcDispatch.dispatch(cmd)
      yield resp
    }
    result match
      case kyo.Result.Success(resp) =>
        assertEquals(resp, Ok)
        assert(effects.toSeq.contains(ShellEffect.TerminateDisplay))
      case other => fail(s"Expected Success, got $other")
  }

  // ── Agent view ───────────────────────────────────────────────────────────

  /** State with the agent window parked in the scratch slot. */
  private def stateWithAgent: (CompositorState, WindowId) =
    val s0 = stateWithOutput.copy(scratch = ScratchSlot.empty.copy(claimant = Some(42)))
    val (s1, _, id) = EventHandler.run(cfg, s0)(WindowHandler.createWindow(None, Some("agentica")))
    val (s2, _, _) = EventHandler.run(cfg, s1)(WindowHandler.mapWindow(id, out1, None, Some("agentica"), Some(42)))
    (s2, id)

  private def agentOf(resp: IpcResponse): Option[AgentView] = resp match
    case StatusResponse(_, agent) => agent
    case other                    => fail(s"Expected StatusResponse, got $other")

  test("dispatch(AgentToggle) runs the key's transition and get-status follows") {
    val (s0, id) = stateWithAgent
    assertEquals(agentOf(dispatch(GetStatus, s0)._3), Some(AgentView.Hidden))
    val (s1, e1, r1) = dispatch(AgentToggle, s0)
    assertEquals(r1, Ok)
    assert(s1.scratch.shown)
    assert(e1.toSeq.contains(ShellEffect.ShowScratch(id, out1)))
    assertEquals(agentOf(dispatch(GetStatus, s1)._3), Some(AgentView.Shown))
    val (s2, e2, r2) = dispatch(AgentToggle, s1)
    assertEquals(r2, Ok)
    assert(!s2.scratch.shown)
    assert(e2.toSeq.contains(ShellEffect.HideScratch(id)))
    assertEquals(agentOf(dispatch(GetStatus, s2)._3), Some(AgentView.Hidden))
  }

  test("dispatch(AgentToggle) on an empty slot opens the overlay; get-status says absent") {
    val s0 = stateWithOutput
    assertEquals(agentOf(dispatch(GetStatus, s0)._3), Some(AgentView.Absent))
    val (s1, e1, r1) = dispatch(AgentToggle, s0)
    assertEquals(r1, Ok)
    assert(s1.chat.open)
    assertEquals(e1.toSeq, Seq(ShellEffect.ShowChat))
    assertEquals(agentOf(dispatch(GetStatus, s1)._3), Some(AgentView.Absent))
  }

  test("dispatch(AgentToggle) while locked changes nothing and replies ok") {
    val (s0, _) = stateWithAgent
    val locked = s0.copy(locked = true)
    val (s1, e1, r1) = dispatch(AgentToggle, locked)
    assertEquals(r1, Ok)
    assertEquals(s1.scratch, locked.scratch)
    assert(e1.isEmpty)
  }

  test("the agent window is not in list-windows") {
    val (s0, _) = stateWithAgent
    assertEquals(dispatch(ListWindows, s0)._3, WindowsListed(Nil))
  }
