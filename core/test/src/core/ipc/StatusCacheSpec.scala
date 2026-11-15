package core.ipc

import munit.FunSuite
import kyo.*
import swc.ipc.StatusResponse
import core.state.{CompositorState, CompositorConfig, EventHandler, InputHandler, OutputHandler, WorkspaceHandler, WindowHandler}
import core.input.{InputEvent, Focus}
import core.output.{OutputId, WorkspaceId}
import core.windows.WindowId
import core.geometry.Vec2

// ── StatusCache: `statusOf` runs only when its inputs changed ───────────────

class StatusCacheSpec extends FunSuite:

  private val cfg  = CompositorConfig.default
  private val out1 = OutputId("HEADLESS-1")

  private def run[A](state: CompositorState)(pipeline: A < EventHandler.Effects)(using Frame) =
    EventHandler.run(cfg, state)(pipeline)

  /** One output, one mapped window (focused, on the output's active workspace). */
  private def stateWithWindow(using Frame): (CompositorState, WindowId) =
    val (s1, _, _) = run(CompositorState.empty)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))
    val id         = WindowId(1L)
    val (s2, _, _) = run(s1)(WindowHandler.mapWindow(id, out1, Some("term"), Some("foot")))
    (s2, id)

  /** Counts every call made to the wrapped `statusOf`. */
  private def counting(): (CompositorState => StatusResponse, () => Int) =
    var calls = 0
    ((s: CompositorState) => { calls += 1; IpcDispatch.statusOf(s) }, () => calls)

  test("a copy of a field statusOf doesn't read -> None, statusOf not called") {
    val (statusOf, calls) = counting()
    val cache             = new StatusCache(statusOf)
    val s0                = CompositorState.empty
    assert(cache.next(s0).isDefined)
    assertEquals(calls(), 1)

    val s1 = s0.copy(cursorX = 12.0, cursorY = 34.0)
    assertEquals(cache.next(s1), None)
    assertEquals(calls(), 1)
  }

  test("1000 PointerMoved commits with no focus change rebuild once, not 1000 times") {
    val (statusOf, calls) = counting()
    val cache             = new StatusCache(statusOf)
    val (s0, id)          = stateWithWindow
    cache.next(s0)
    assertEquals(calls(), 1)

    var s = s0
    for i <- 1 to 1000 do
      val (ns, _, _) = run(s)(InputHandler.handle(
        InputEvent.PointerMoved(i.toDouble, i.toDouble, i.toLong, Focus(id, Vec2(1.0, 1.0)))
      ))
      s = ns
      cache.next(s)

    assertEquals(calls(), 1)
  }

  test("a workspace switch, a focused-title change and an agent view change each rebuild") {
    val (s0, id) = stateWithWindow

    val wsCache = new StatusCache(IpcDispatch.statusOf)
    assert(wsCache.next(s0).isDefined)
    val (s1, _, _) = run(s0)(WorkspaceHandler.switchWorkspace(WorkspaceId(2)))
    assert(wsCache.next(s1).isDefined, "workspace switch")

    val titleCache = new StatusCache(IpcDispatch.statusOf)
    assert(titleCache.next(s0).isDefined)
    val (s2, _, _) = run(s0)(WindowHandler.updateProps(id, Some("new title"), Some("foot")))
    assert(titleCache.next(s2).isDefined, "focused-title change")

    val scratchCache = new StatusCache(IpcDispatch.statusOf)
    assert(scratchCache.next(s0).isDefined)
    val s3 = s0.copy(scratch = s0.scratch.copy(window = Some(WindowId(2L)), shown = true))
    assert(scratchCache.next(s3).isDefined, "agent view change")
  }

  test("a change statusOf maps to an equal status -> None") {
    val (statusOf, calls) = counting()
    val cache             = new StatusCache(statusOf)
    val (s0, _)           = stateWithWindow
    assert(cache.next(s0).isDefined)
    assertEquals(calls(), 1)

    // A freshly built `outputs` Map with the same entries: not `eq` to the
    // held reference, so `next` rebuilds, but the rebuilt status is `==` the
    // held one, so the second rebuild still yields None.
    val s1 = s0.copy(outputs = s0.outputs.updated(out1, s0.outputs(out1)))
    assert(!s1.outputs.eq(s0.outputs), "test is vacuous unless the copy is a distinct reference")
    assertEquals(cache.next(s1), None)
    assertEquals(calls(), 2)
  }
