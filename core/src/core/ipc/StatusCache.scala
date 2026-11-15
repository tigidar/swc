package core.ipc

import swc.ipc.StatusResponse
import core.state.{CompositorState, ScratchSlot}
import core.output.{OutputId, OutputInfo}

/** Caches the `StatusResponse` built from `IpcDispatch.statusOf`, keyed on
  * reference identity of the four `CompositorState` fields it reads
  * (`outputOrder`, `outputs`, `focusedOutput`, `scratch`). `commitState` runs
  * on every committed state, pointer motion included; most of those commits
  * `copy` a field `statusOf` never reads (e.g. `cursorX`/`cursorY`), so the
  * held references are still `eq` and `next` returns `None` without calling
  * `statusOf` at all. One instance lives in `IpcServer`, replacing the
  * `statusOf` + compare that used to run unconditionally in `statusChanged`.
  */
final class StatusCache(statusOf: CompositorState => StatusResponse = IpcDispatch.statusOf):

  private var lastOutputOrder:   List[OutputId]            = null
  private var lastOutputs:       Map[OutputId, OutputInfo] = null
  private var lastFocusedOutput: Option[OutputId]          = null
  private var lastScratch:       ScratchSlot                = null
  private var lastStatus:        StatusResponse             = null

  /** `None` when none of the four fields changed by reference since the last
    * call (no `statusOf` call at all); otherwise `Some(status)` only when the
    * rebuilt status differs from the last one held (`==`, as before), else
    * `None`.
    */
  def next(s: CompositorState): Option[StatusResponse] =
    if lastOutputOrder.eq(s.outputOrder) && lastOutputs.eq(s.outputs)
       && lastFocusedOutput.eq(s.focusedOutput) && lastScratch.eq(s.scratch)
    then None
    else
      lastOutputOrder   = s.outputOrder
      lastOutputs       = s.outputs
      lastFocusedOutput = s.focusedOutput
      lastScratch       = s.scratch
      val status = statusOf(s)
      if status == lastStatus then None
      else
        lastStatus = status
        Some(status)
