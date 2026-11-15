package core.state

import munit.FunSuite
import core.windows.WindowId

class WindowHandlerSpec extends FunSuite, StateHarness:

  // ── createWindow + mapWindow ──────────────────────────────────────

  test("createWindow assigns sequential IDs") {
    val s0 = stateWithOutput
    val (s1, _, id1) = run(s0)(WindowHandler.createWindow(Some("first"), None))
    val (s2, _, id2) = run(s1)(WindowHandler.createWindow(Some("second"), None))
    assertEquals(WindowId.value(id1), 0L)
    assertEquals(WindowId.value(id2), 1L)
  }

  test("mapWindow adds window to output's active workspace") {
    val s0 = stateWithOutput
    val (s1, _, id) = run(s0)(WindowHandler.createWindow(Some("w"), None))
    val (s2, _, _) = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    val ws = s2.outputs(out1).active
    assert(ws.windows.get(id).isDefined)
    assertEquals(ws.windows.get(id).get.mapped, true)
    assertEquals(ws.focus.focused, Some(id))
  }

  test("mapWindow emits RetileOutput and SetKeyboardFocus") {
    val s0 = stateWithOutput
    val (s1, _, id) = run(s0)(WindowHandler.createWindow(Some("w"), None))
    val (_, effects, _) = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.RetileOutput(out1)), s"expected RetileOutput in $effectSeq")
    assert(effectSeq.contains(ShellEffect.SetKeyboardFocus(id)), s"expected SetKeyboardFocus in $effectSeq")
  }

  // ── unmapWindow ─────────────────────────────────────────────────────

  test("unmapWindow clears mapped flag and transfers focus") {
    val s0 = stateWithOutput
    val (s1, _, id1) = run(s0)(WindowHandler.createWindow(Some("a"), None))
    val (s2, _, id2) = run(s1)(WindowHandler.createWindow(Some("b"), None))
    val (s3, _, _) = run(s2)(WindowHandler.mapWindow(id1, out1, Some("a"), None))
    val (s4, _, _) = run(s3)(WindowHandler.mapWindow(id2, out1, Some("b"), None))
    val (s5, _, _) = run(s4)(WindowHandler.unmapWindow(id2))
    val ws = s5.outputs(out1).active
    assertEquals(ws.windows.get(id2).get.mapped, false)
    assertEquals(ws.focus.focused, Some(id1))
  }

  test("unmapWindow emits RetileOutput") {
    val s0 = stateWithOutput
    val (s1, _, id) = run(s0)(WindowHandler.createWindow(Some("w"), None))
    val (s2, _, _) = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    val (_, effects, _) = run(s2)(WindowHandler.unmapWindow(id))
    assert(effects.toSeq.exists(_.isInstanceOf[ShellEffect.RetileOutput]))
  }

  // ── destroyWindow ──────────────────────────────────────────────────

  test("destroyWindow removes window from workspace") {
    val s0 = stateWithOutput
    val (s1, _, id) = run(s0)(WindowHandler.createWindow(Some("w"), None))
    val (s2, _, _) = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    val (s3, _, _) = run(s2)(WindowHandler.destroyWindow(id))
    assertEquals(s3.outputs(out1).active.windows.get(id), None)
  }

  test("destroyWindow cancels grab on that window") {
    val s0 = stateWithOutput
    val (s1, _, id) = run(s0)(WindowHandler.createWindow(Some("w"), None))
    val (s2, _, _) = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    val grab = GrabState.Moving(id, 0.0, 0.0, 0, 0)
    val s3 = s2.copy(grabState = Some(grab))
    val (s4, _, _) = run(s3)(WindowHandler.destroyWindow(id))
    assertEquals(s4.grabState, None)
  }

  // ── app id and title ───────────────────────────────────────────────

  private def mapped(s0: CompositorState, c: CompositorConfig = cfg) =
    val (s1, _, id) = EventHandler.run(c, s0)(WindowHandler.createWindow(Some("w"), Some("bro")))
    val (s2, _, _) = EventHandler.run(c, s1)(WindowHandler.mapWindow(id, out1, Some("w"), Some("bro")))
    (s2, id)

  private def props(s: CompositorState, id: WindowId) =
    s.findWindow(id).flatMap((o, w) => s.outputs(o).workspaces(w).windows.get(id))

  test("mapWindow stores the app id") {
    val (s, id) = mapped(stateWithOutput)
    assertEquals(props(s, id).flatMap(_.appId), Some("bro"))
  }

  test("WindowPropsChanged retitles a mapped window and leaves geometry, focus and mapped alone, no effect") {
    import core.geometry.Rect
    import core.input.InputEvent
    val (s0, id) = mapped(stateWithOutput)
    val (s1, _, _) = run(s0)(WindowHandler.updateGeometry(id, Rect(0, 0, 800, 600)))
    val (s2, effects, _) = run(s1)(InputHandler.handle(InputEvent.WindowPropsChanged(id, Some("t2"), Some("bro"))))
    assertEquals(effects.toSeq, Seq.empty)
    val before = props(s1, id).get
    val after  = props(s2, id).get
    assertEquals(after.title, Some("t2"))
    assertEquals(after, before.copy(title = Some("t2")))
    assertEquals(s2.findWindow(id), s1.findWindow(id))
    assertEquals(s2.outputs(out1).active.focus, s1.outputs(out1).active.focus)
  }

  test("WindowPropsChanged changes the app id without re-applying window rules") {
    import core.input.InputEvent
    import core.output.WorkspaceId
    val ruleCfg = cfg.copy(windowRules = List(WindowRule("x", workspace = Some(3))))
    val (s0, id) = mapped(stateWithOutput, ruleCfg)
    val (s1, effects, _) = EventHandler.run(ruleCfg, s0)(
      InputHandler.handle(InputEvent.WindowPropsChanged(id, Some("w"), Some("x"))))
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(props(s1, id).flatMap(_.appId), Some("x"))
    assertEquals(s1.findWindow(id), Some((out1, WorkspaceId(1))))
  }

  test("WindowPropsChanged for an unknown id leaves the state unchanged and emits nothing") {
    import core.input.InputEvent
    val (s0, _) = mapped(stateWithOutput)
    val (s1, effects, _) = run(s0)(InputHandler.handle(InputEvent.WindowPropsChanged(WindowId(99), Some("t"), Some("a"))))
    assertEquals(s1, s0)
    assertEquals(effects.toSeq, Seq.empty)
  }

  // ── follow ──────────────────────────────────────────────────────────

  test("mapWindow with follow on a hidden target workspace switches the target output to it and focuses the window") {
    import core.output.WorkspaceId
    val s0 = stateWithOutput
    val ruleCfg = cfg.copy(windowRules = List(WindowRule("bg", workspace = Some(3), follow = Some(true))))
    val (s1, _, id) = EventHandler.run(ruleCfg, s0)(WindowHandler.createWindow(Some("bg"), Some("bg")))
    val (s2, effects, _) = EventHandler.run(ruleCfg, s1)(WindowHandler.mapWindow(id, out1, Some("bg"), Some("bg")))
    assertEquals(s2.outputs(out1).activeWorkspace, WorkspaceId(3))
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.ShowWindow(id)), effectSeq.toString)
    assert(effectSeq.contains(ShellEffect.RetileOutput(out1)), effectSeq.toString)
    assertEquals(effectSeq.last, ShellEffect.SetKeyboardFocus(id))
    assertEquals(s2.outputs(out1).active.focus.focused, Some(id))
  }

  test("mapWindow with follow absent on a hidden target workspace keeps today's HideWindow behaviour: no switch, no focus") {
    import core.output.WorkspaceId
    val s0 = stateWithOutput
    val ruleCfg = cfg.copy(windowRules = List(WindowRule("bg", workspace = Some(3))))
    val (s1, _, id) = EventHandler.run(ruleCfg, s0)(WindowHandler.createWindow(Some("bg"), Some("bg")))
    val (s2, effects, _) = EventHandler.run(ruleCfg, s1)(WindowHandler.mapWindow(id, out1, Some("bg"), Some("bg")))
    assertEquals(s2.outputs(out1).activeWorkspace, WorkspaceId(1))
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.HideWindow(id)), effectSeq.toString)
    assert(!effectSeq.exists(_.isInstanceOf[ShellEffect.SetKeyboardFocus]), effectSeq.toString)
  }

  // ── Pipeline composition ───────────────────────────────────────────

  test("multiple operations compose in a single pipeline") {
    val s0 = stateWithOutput
    val (s1, effects, (id1, id2)) = run(s0) {
      for
        a <- WindowHandler.createWindow(Some("first"), None)
        b <- WindowHandler.createWindow(Some("second"), None)
        _ <- WindowHandler.mapWindow(a, out1, Some("first"), None)
        _ <- WindowHandler.mapWindow(b, out1, Some("second"), None)
      yield (a, b)
    }
    val ws = s1.outputs(out1).active
    assertEquals(ws.windows.size, 2)
    assertEquals(ws.focus.focused, Some(id2))
    assertEquals(effects.toSeq.count(_.isInstanceOf[ShellEffect.RetileOutput]), 2)
  }
