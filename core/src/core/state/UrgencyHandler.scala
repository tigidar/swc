package core.state

import kyo.*
import core.output.{OutputId, WorkspaceId}
import core.windows.WindowId

/**
 * Window urgency: an xdg-activation-v1 request for a window that
 * does not have keyboard focus marks it urgent instead of stealing focus;
 * `Super+U` jumps to the oldest urgent window (awesome
 * `awful.client.urgent.jumpto`); keyboard focus clears urgency.
 */
object UrgencyHandler:

  /**
   * A client asked to activate `id` (xdg_activation_v1.activate). The window
   * with keyboard focus (focused output, active workspace) is left alone;
   * any other known window turns urgent and joins the end of the order.
   */
  def activationRequest(id: WindowId)(using Frame): Unit < Var[CompositorState] =
    Var.update[CompositorState] { s =>
      val hasFocus = s.activeFocusModel.focused.contains(id)
      s.findWindow(id) match
        case Some((oid, wsId)) if !hasFocus =>
          s.updateOutput(oid)(o => o.copy(workspaces = o.workspaces.updatedWith(wsId)(_.map(ws =>
            ws.copy(windows = ws.windows.get(id).fold(ws.windows)(w => ws.windows.add(w.copy(urgent = true))))))))
            .copy(urgentOrder = if s.urgentOrder.contains(id) then s.urgentOrder else s.urgentOrder :+ id)
        case _ => s
    }.unit

  /**
   * `Super+U`: show the oldest urgent window — focus its output, switch that
   * output to its workspace, un-minimize it — and focus it, which clears its
   * urgency. No urgent window: a no-op that keeps focus.
   */
  def jumpToUrgent(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- oldest(s) match
        case None => EventHandler.noOp
        case Some((id, oid, wsId)) =>
          val out = s.outputs(oid)
          val ws  = out.workspaces(wsId)
          val win = ws.windows.get(id).get
          val wl  = if win.minimized then ws.windows.add(win.copy(minimized = false)) else ws.windows
          val target = ws.copy(windows = wl, focus = ws.focus.focus(id, wl),
            minimized = ws.minimized.filterNot(_ == id))
          val (cx, cy) = out.center
          for
            _ <- Var.set(s.updateOutput(oid)(o => o.copy(workspaces = o.workspaces.updated(wsId, target)))
                   .copy(focusedOutput = Some(oid)))
            _ <- if s.focusedOutput.contains(oid) then EventHandler.noOp
                 else Emit.value(ShellEffect.WarpCursor(cx, cy))
            _ <- if out.activeWorkspace != wsId then WorkspaceHandler.switchWorkspace(wsId)
                 else
                   for
                     _ <- if !win.minimized then EventHandler.noOp
                          else Emit.value(ShellEffect.ShowWindow(id)).andThen(Emit.value(ShellEffect.RetileOutput(oid)))
                     _ <- Emit.value(ShellEffect.SetKeyboardFocus(id))
                   yield ()
          yield ()
    yield ()

  /** The oldest urgent mapped window and where it lives. */
  def oldest(s: CompositorState): Option[(WindowId, OutputId, WorkspaceId)] =
    s.urgentOrder.iterator.flatMap { id =>
      s.findWindow(id).filter { (oid, wsId) =>
        s.outputs(oid).workspaces(wsId).windows.get(id).exists(w => w.urgent && w.mapped)
      }.map((oid, wsId) => (id, oid, wsId))
    }.nextOption()

  /**
   * Clear the urgency of every window `effects` give keyboard focus. Applied
   * by [[EventHandler.run]] to every run; skipped while locked, when the
   * shell drops focus effects (unlock re-emits them).
   */
  def clearFocused(s: CompositorState, effects: Chunk[ShellEffect]): CompositorState =
    if s.locked || s.urgentOrder.isEmpty then s
    else effects.foldLeft(s) {
      case (acc, ShellEffect.SetKeyboardFocus(id)) => clear(acc, id)
      case (acc, _)                                => acc
    }

  private def clear(s: CompositorState, id: WindowId): CompositorState =
    if !s.urgentOrder.contains(id) then s
    else
      val cleared = s.findWindow(id).fold(s) { (oid, wsId) =>
        s.updateOutput(oid)(o => o.copy(workspaces = o.workspaces.updatedWith(wsId)(_.map(ws =>
          ws.copy(windows = ws.windows.get(id).fold(ws.windows)(w => ws.windows.add(w.copy(urgent = false))))))))
      }
      cleared.copy(urgentOrder = s.urgentOrder.filterNot(_ == id))
