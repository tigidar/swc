package core.state

import munit.FunSuite
import core.output.{OutputId, WorkspaceId}

/**
 * Window lookup across outputs. Every other handler spec uses one
 * output; these place the window on the second output, where
 * `CompositorState.findWindow` used to stop at the first output and return
 * `None` (click focus cleared the keyboard focus; closed windows stayed tiled).
 */
class MultiOutputWindowSpec extends FunSuite, StateHarness:

  private val out2 = OutputId("DVI-I-1")

  /** Two outputs (out1 focused), a window `a` on out1 and a window `b` on out2. */
  private def twoOutputsTwoWindows =
    val (s0, _, _) = run(stateWithOutput)(OutputHandler.addOutput(out2, 2560, 1440, 1920, 0))
    val (s1, _, a) = run(s0)(WindowHandler.createWindow(Some("a"), None))
    val (s2, _, b) = run(s1)(WindowHandler.createWindow(Some("b"), None))
    val (s3, _, _) = run(s2)(WindowHandler.mapWindow(a, out1, Some("a"), None))
    val (s4, _, _) = run(s3)(WindowHandler.mapWindow(b, out2, Some("b"), None))
    (s4, a, b)

  test("findWindow finds a window on the second output") {
    val (s, a, b) = twoOutputsTwoWindows
    assertEquals(s.findWindow(a), Some((out1, WorkspaceId(1))))
    assertEquals(s.findWindow(b), Some((out2, WorkspaceId(1))))
  }

  test("requestFocus on a second-output window focuses it, does not clear focus") {
    val (s, a, b) = twoOutputsTwoWindows
    val (s1, _, _) = run(s)(WindowActions.requestFocus(a))
    val (s2, effects, _) = run(s1)(WindowActions.requestFocus(b))
    assertEquals(s2.outputs(out2).active.focus.focused, Some(b))
    assertEquals(effects.toSeq, Seq(ShellEffect.SetKeyboardFocus(b)))
  }

  test("unmapWindow on the second output clears its mapped flag") {
    val (s, _, b) = twoOutputsTwoWindows
    val (s1, _, _) = run(s)(WindowHandler.unmapWindow(b))
    assertEquals(s1.outputs(out2).active.windows.get(b).map(_.mapped), Some(false))
  }

  test("destroyWindow on the second output removes it") {
    val (s, _, b) = twoOutputsTwoWindows
    val (s1, effects, _) = run(s)(WindowHandler.destroyWindow(b))
    assertEquals(s1.findWindow(b), None)
    assertEquals(s1.outputs(out2).active.windows.get(b), None)
    assert(effects.toSeq.contains(ShellEffect.RetileOutput(out2)))
  }
