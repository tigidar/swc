package core.state

import kyo.*
import core.windows.WindowId
import core.output.{OutputId, OutputOrder, WorkspaceId}

/**
 * Pure workspace-navigation handlers.
 *
 * Switch the focused output between its 9 workspaces and move the focused
 * window to another workspace (same output) or to another output's active
 * workspace, emitting the show/hide/retile/focus [[ShellEffect]]s the shell
 * needs to mirror the change.
 */
object WorkspaceHandler:

  /** Switch the focused output to a different workspace. */
  def switchWorkspace(wsId: WorkspaceId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
        case None => EventHandler.noOp
        case Some(oid) => switchWorkspaceOn(oid, wsId)
    yield ()

  /**
   * Switch output `oid` to workspace `wsId`, whether or not it is the
   * focused output (for `follow`: a window rule may target any
   * output). A no-op if `oid` is unknown or `wsId` is already active there.
   */
  def switchWorkspaceOn(oid: OutputId, wsId: WorkspaceId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.outputs.get(oid) match
        case None => EventHandler.noOp
        case Some(out) if out.activeWorkspace == wsId =>
          EventHandler.noOp // already on this workspace
        case Some(out) =>
          val oldWs = out.active
          val newWs = out.workspaces(wsId)
          for
            // Hide old workspace windows
            _ <- emitForAll(oldWs.windows.ordered.filter(id => oldWs.windows.get(id).exists(_.mapped)), ShellEffect.HideWindow(_))
            // Show new workspace windows; minimized ones stay hidden
            _ <- emitForAll(newWs.windows.ordered.filter(id => newWs.windows.get(id).exists(_.shown)), ShellEffect.ShowWindow(_))
            // Update active workspace, remembering the one we leave
            _ <- Var.set(s.updateOutput(oid)(_.copy(activeWorkspace = wsId, previousWorkspace = Some(out.activeWorkspace))))
            // Retile and focus
            _ <- Emit.value(ShellEffect.RetileOutput(oid))
            _ <- EventHandler.emitFocusChange(newWs.focus)
          yield ()
    yield ()

  /**
   * Switch the focused output `delta` workspaces along, wrapping around the
   * 1..9 range (awesomewm's `viewprev` / `viewnext`). Empty workspaces are not
   * skipped: Super+Right from workspace 9 lands on workspace 1.
   */
  def cycleWorkspace(delta: Int)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput.flatMap(s.outputs.get) match
        case None => EventHandler.noOp
        case Some(out) =>
          val count  = WorkspaceId.all.size
          val index  = WorkspaceId.value(out.activeWorkspace) - 1
          val target = Math.floorMod(index + delta, count) + 1
          switchWorkspace(WorkspaceId(target))
    yield ()

  /**
   * Switch the focused output back to the workspace it showed before
   * (awesome `awful.tag.history.restore`). The switch records the
   * workspace it leaves, so pressing again toggles. No previous workspace is
   * a no-op (keeps focus).
   */
  def restorePreviousWorkspace(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focused.flatMap(_.previousWorkspace) match
        case None     => EventHandler.noOp
        case Some(ws) => switchWorkspace(ws)
    yield ()

  /** Move the focused window to a workspace on the same output. */
  def moveWindowToWorkspace(wsId: WorkspaceId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    moveFocusedToWorkspace(wsId, follow = false)

  /**
   * Move the focused window to workspace `wsId` on the same output, then
   * switch the output to `wsId` (`Super+Ctrl+Shift+1..9`). The
   * window keeps keyboard focus; no transient focus change to the source
   * workspace is emitted. No focused window, or already on `wsId`, is a
   * no-op that keeps focus.
   */
  def moveWindowToWorkspaceAndFollow(wsId: WorkspaceId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    moveFocusedToWorkspace(wsId, follow = true)

  /**
   * `follow = false` hides the window and leaves the output on its workspace;
   * `follow = true` records the move silently and lets [[switchWorkspace]]
   * emit the hide/show/retile/focus effects.
   */
  private def moveFocusedToWorkspace(wsId: WorkspaceId, follow: Boolean)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
        case None => EventHandler.noOp
        case Some(oid) =>
          val out = s.outputs(oid)
          val currentWs = out.active
          currentWs.focus.focused match
            case _ if out.activeWorkspace == wsId => EventHandler.noOp // already there
            case None => EventHandler.noOp
            case Some(wid) =>
              val winState = currentWs.windows.get(wid)
              winState match
                case None => EventHandler.noOp
                case Some(ws) =>
                  val newCurrentWindows = currentWs.windows.remove(wid)
                  val updatedCurrent = currentWs.copy(
                    windows = newCurrentWindows,
                    focus   = currentWs.focus.unfocus(wid, newCurrentWindows)
                  )
                  val targetWs = out.workspaces(wsId)
                  val newTargetWindows = targetWs.windows.add(ws)
                  val updatedTarget = targetWs.copy(
                    windows = newTargetWindows,
                    focus   = targetWs.focus.focus(wid, newTargetWindows)
                  )
                  val moved = s.updateOutput(oid)(o => o.copy(
                    workspaces = o.workspaces
                      .updated(o.activeWorkspace, updatedCurrent)
                      .updated(wsId, updatedTarget)
                  ))
                  if follow then Var.set(moved).andThen(switchWorkspace(wsId))
                  else
                    for
                      _ <- Var.set(moved)
                      _ <- Emit.value(ShellEffect.HideWindow(wid))
                      _ <- Emit.value(ShellEffect.RetileOutput(oid))
                      _ <- EventHandler.emitFocusChange(updatedCurrent.focus)
                    yield ()
    yield ()

  /** Move the focused window to a different output's active workspace. */
  def moveWindowToOutputByIndex(index: Int)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.outputOrder.lift(index) match
        case Some(dstOid) => moveFocusedWindowTo(dstOid, follow = false)
        case None         => EventHandler.noOp
    yield ()

  /**
   * Move the focused window to the next output in the spatial order,
   * wrapping (awesome `c:move_to_screen()`). Focus follows the
   * window: the target becomes the focused output, the cursor warps to its
   * centre and the window keeps keyboard focus. One output, or no focused
   * window, is a no-op that keeps focus.
   */
  def moveWindowToNextOutput(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      ordered = OutputOrder.spatial(s.outputs.values)
      cur     = s.focusedOutput.map(ordered.indexOf).getOrElse(-1)
      _ <- if ordered.size <= 1 || cur < 0 then EventHandler.noOp
           else moveFocusedWindowTo(ordered((cur + 1) % ordered.size), follow = true)
    yield ()

  /**
   * Move the focused window of the focused output to `dstOid`'s active
   * workspace. `follow = false` (`Super+Shift+F<n>`) keeps the source output
   * focused; `follow = true` (`Super+O`) focuses `dstOid`, warps the cursor
   * to its centre and keeps the window focused.
   */
  private def moveFocusedWindowTo(dstOid: OutputId, follow: Boolean)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
        case None => EventHandler.noOp
        case Some(srcOid) if srcOid == dstOid => EventHandler.noOp // same output
        case Some(srcOid) =>
          val srcOut = s.outputs(srcOid)
          val srcWs = srcOut.active
          srcWs.focus.focused match
            case None => EventHandler.noOp
            case Some(wid) =>
              srcWs.windows.get(wid) match
                case None => EventHandler.noOp
                case Some(winState) =>
                  val dstOut = s.outputs(dstOid)
                  val dstWs = dstOut.active
                  val newSrcWindows = srcWs.windows.remove(wid)
                  val newSrcWs = srcWs.copy(
                    windows = newSrcWindows,
                    focus   = srcWs.focus.unfocus(wid, newSrcWindows)
                  )
                  val newDstWindows = dstWs.windows.add(winState)
                  val newDstWs = dstWs.copy(
                    windows = newDstWindows,
                    focus   = dstWs.focus.focus(wid, newDstWindows)
                  )
                  val moved = s
                    .updateOutput(srcOid)(o => o.updateActive(_ => newSrcWs))
                    .updateOutput(dstOid)(o => o.updateActive(_ => newDstWs))
                  for
                    _ <- Var.set(if follow then moved.copy(focusedOutput = Some(dstOid)) else moved)
                    _ <- Emit.value(ShellEffect.RetileOutput(srcOid))
                    _ <- Emit.value(ShellEffect.RetileOutput(dstOid))
                    _ <-
                      if follow then
                        val (cx, cy) = dstOut.center
                        Emit.value(ShellEffect.WarpCursor(cx, cy)).andThen(EventHandler.emitFocusChange(newDstWs.focus))
                      else EventHandler.emitFocusChange(newSrcWs.focus)
                  yield ()
    yield ()

  /** Emit a ShellEffect for each WindowId in the list. No-op for empty list. */
  private def emitForAll(ids: List[WindowId], f: WindowId => ShellEffect)(using Frame): Unit < Emit[ShellEffect] =
    ids match
      case Nil => ((): Unit < Emit[ShellEffect])
      case head :: Nil => Emit.value(f(head))
      case head :: tail => Emit.value(f(head)).andThen(emitForAll(tail, f))
