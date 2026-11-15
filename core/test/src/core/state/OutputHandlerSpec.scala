package core.state

import munit.FunSuite
import core.output.{OutputId, WorkspaceId}

class OutputHandlerSpec extends FunSuite, StateHarness:

  test("addOutput creates output with 9 empty workspaces") {
    val s0 = CompositorState.empty
    val (s1, _, _) = run(s0)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))
    assert(s1.outputs.contains(out1))
    assertEquals(s1.outputs(out1).workspaces.size, 9)
    assertEquals(s1.outputs(out1).activeWorkspace, WorkspaceId(1))
  }

  test("first output is auto-focused") {
    val s0 = CompositorState.empty
    val (s1, _, _) = run(s0)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))
    assertEquals(s1.focusedOutput, Some(out1))
  }

  test("second output does not steal focus") {
    val out2 = OutputId("DP-1")
    val s0 = CompositorState.empty
    val (s1, _, _) = run(s0)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))
    val (s2, _, _) = run(s1)(OutputHandler.addOutput(out2, 1920, 1080, 1920, 0))
    assertEquals(s2.focusedOutput, Some(out1))
  }

  // ── updateOutputGeometry (wlroots moves auto-placed outputs) ──

  test("updateOutputGeometry moves the output and translates its usable area") {
    val (s1, _, _) = run(CompositorState.empty)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))
    val (s2, _, _) = run(s1)(OutputHandler.updateUsableArea(out1, core.geometry.Rect(0, 30, 1920, 1050)))
    val (s3, effs, _) = run(s2)(OutputHandler.updateOutputGeometry(out1, 1920, 1080, 1920, 1080))
    val out = s3.outputs(out1)
    assertEquals((out.layoutX, out.layoutY), (1920, 1080))
    assertEquals(out.usableArea, core.geometry.Rect(1920, 1110, 1920, 1050))
    assertEquals(effs.toList, List(ShellEffect.RetileOutput(out1)))
  }

  test("updateOutputGeometry with a new size resets the usable area to the full output") {
    val (s1, _, _) = run(CompositorState.empty)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))
    val (s2, _, _) = run(s1)(OutputHandler.updateUsableArea(out1, core.geometry.Rect(0, 30, 1920, 1050)))
    val (s3, _, _) = run(s2)(OutputHandler.updateOutputGeometry(out1, 1080, 1920, 0, 0))
    assertEquals(s3.outputs(out1).usableArea, core.geometry.Rect(0, 0, 1080, 1920))
  }

  test("updateOutputGeometry with unchanged geometry is a no-op") {
    val (s1, _, _) = run(CompositorState.empty)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))
    val (s2, effs, _) = run(s1)(OutputHandler.updateOutputGeometry(out1, 1920, 1080, 0, 0))
    assertEquals(s2, s1)
    assertEquals(effs.toList, Nil)
  }

  test("updateOutputGeometry for an unknown output is a no-op") {
    val (s1, _, _) = run(CompositorState.empty)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))
    val (s2, effs, _) = run(s1)(OutputHandler.updateOutputGeometry(OutputId("DP-9"), 1920, 1080, 5, 5))
    assertEquals(s2, s1)
    assertEquals(effs.toList, Nil)
  }
