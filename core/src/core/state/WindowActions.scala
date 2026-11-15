package core.state

import kyo.*
import core.windows.{Maximize, WindowId, WindowList}

/**
 * Pure actions on the focused window of the focused output's active
 * workspace: toggle floating / fullscreen, cycle focus to the next or
 * previous mapped window or back through the focus history, swap the focused window with a neighbour or the master, minimize and restore windows, maximize them, keep them on top, and request focus on a specific window. Each emits the retile /
 * focus / raise [[ShellEffect]]s the shell applies to wlroots.
 */
object WindowActions:

  /** Toggle the focused window between tiled and floating. */
  def toggleFloating(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
        case None => EventHandler.noOp
        case Some(oid) =>
          val out = s.outputs(oid)
          val ws = out.active
          ws.focus.focused match
            case None => EventHandler.noOp
            case Some(wid) =>
              ws.windows.get(wid) match
                case None => EventHandler.noOp
                case Some(win) =>
                  val newFloating = !win.floating
                  val updated = win.copy(floating = newFloating, fullscreen = false)
                  for
                    _ <- Var.set(s.updateOutput(oid)(_.updateActive(w =>
                      w.copy(windows = w.windows.add(updated)))))
                    _ <- Emit.value(ShellEffect.RetileOutput(oid))
                    _ <- if newFloating then Emit.value(ShellEffect.RaiseWindow(wid))
                         else ((): Unit < Emit[ShellEffect])
                  yield ()
    yield ()

  /** Toggle the focused window between normal and fullscreen. */
  def toggleFullscreen(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
        case None => EventHandler.noOp
        case Some(oid) =>
          val out = s.outputs(oid)
          val ws = out.active
          ws.focus.focused match
            case None => EventHandler.noOp
            case Some(wid) =>
              ws.windows.get(wid) match
                case None => EventHandler.noOp
                case Some(win) =>
                  val newFs = !win.fullscreen
                  val updated = win.copy(fullscreen = newFs, floating = false)
                  val fsEffect =
                    if newFs then ShellEffect.SetFullscreen(wid, out.layoutX, out.layoutY, out.width, out.height)
                    else ShellEffect.UnsetFullscreen(wid)
                  for
                    _ <- Var.set(s.updateOutput(oid)(_.updateActive(w =>
                      w.copy(windows = w.windows.add(updated)))))
                    _ <- Emit.value(fsEffect)
                    _ <- Emit.value(ShellEffect.RetileOutput(oid))
                  yield ()
    yield ()

  /**
   * Move focus `delta` steps (wrapping) through the shown windows of the
   * active workspace, in `windows.ordered`; floating and fullscreen windows
   * take part, minimized ones not. No focused window: `+1` takes the first, `-1` the last.
   */
  def cycleFocus(delta: Int)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
        case None => EventHandler.noOp
        case Some(oid) =>
          val out = s.outputs(oid)
          val ws = out.active
          val mapped = ws.windows.ordered.filter(id => ws.windows.get(id).exists(_.shown))
          mapped match
            case Nil => EventHandler.noOp
            case _ :: Nil => EventHandler.noOp // single window
            case _ =>
              val currentIdx = ws.focus.focused.map(mapped.indexOf).getOrElse(-1)
              val n = mapped.size
              val nextIdx =
                if currentIdx < 0 then (if delta >= 0 then 0 else n - 1)
                else Math.floorMod(currentIdx + delta, n)
              requestFocus(mapped(nextIdx))
    yield ()

  /**
   * Focus the most recent other window of the active workspace's focus
   * history ([[core.windows.FocusModel.previous]]); pressed again, it returns
   * (toggles between the two latest). No output or no such window: no-op.
   */
  def focusHistoryBack(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.activeWorkspace.flatMap(ws => ws.focus.previous(ws.windows)) match
        case Some(id) => requestFocus(id)
        case None     => EventHandler.noOp
    yield ()

  /**
   * Swap the focused window with its mapped neighbour `delta` steps away
   * (wrapping; [[core.windows.WindowList.swapByIdx]]) and retile. Focus
   * stays on the moved window. No output, no focus or fewer than two mapped
   * windows: no-op.
   */
  def swapFocused(delta: Int)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    rearrangeFocused(_.swapByIdx(_, delta))

  /**
   * Swap the focused window with the master ([[core.windows.WindowList.swapToMaster]])
   * and retile; focus stays on it. Already master, no output or no focus:
   * no-op.
   */
  def moveFocusedToMaster(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    rearrangeFocused(_.swapToMaster(_))

  private def rearrangeFocused(f: (WindowList, WindowId) => WindowList)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
        case None => EventHandler.noOp
        case Some(oid) =>
          val ws = s.outputs(oid).active
          ws.focus.focused match
            case None => EventHandler.noOp
            case Some(wid) =>
              val swapped = f(ws.windows, wid)
              if swapped == ws.windows then EventHandler.noOp
              else
                for
                  _ <- Var.set(s.updateOutput(oid)(_.updateActive(_.copy(windows = swapped))))
                  _ <- Emit.value(ShellEffect.RetileOutput(oid))
                yield ()
    yield ()

  /** Minimize the focused window (`Super+N`); none focused is a no-op. */
  def minimizeFocused(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.activeFocusModel.focused match
        case Some(id) => minimize(id)
        case None     => EventHandler.noOp
    yield ()

  /**
   * Minimize `id` (awesome `c.minimized = true`): it stays mapped
   * but is hidden, leaves the arrangement and the focus history, and goes on
   * top of its workspace's minimized stack. When it had focus, focus moves to
   * the next shown window of that workspace (cleared when none is left; only
   * on an active workspace). Absent, unmapped or already minimized: no-op.
   * Shared by `Super+N` and the client's `set_minimized` request.
   */
  def minimize(id: WindowId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.findWindow(id) match
        case None => EventHandler.noOp
        case Some((oid, wsId)) =>
          val out = s.outputs(oid)
          val ws  = out.workspaces(wsId)
          ws.windows.get(id) match
            case Some(win) if win.shown =>
              val wl = ws.windows.add(win.copy(minimized = true))
              val updated = ws.copy(
                windows   = wl,
                focus     = ws.focus.unfocus(id, wl),
                minimized = id :: ws.minimized.filterNot(_ == id)
              )
              val onActive = out.activeWorkspace == wsId
              for
                _ <- Var.set(s.updateOutput(oid)(o => o.copy(workspaces = o.workspaces.updated(wsId, updated))))
                _ <- Emit.value(ShellEffect.HideWindow(id))
                _ <- Emit.value(ShellEffect.RetileOutput(oid))
                _ <- if onActive && ws.focus.focused.contains(id) then EventHandler.emitFocusChange(updated.focus)
                     else EventHandler.noOp
              yield ()
            case _ => EventHandler.noOp
    yield ()

  /**
   * Restore the most recently minimized window of the focused output's
   * active workspace and focus it (awesome `awful.client.restore`;
   * `Super+Ctrl+N`). Stale stack entries (closed, remapped) are
   * dropped. Nothing minimized: no-op that keeps focus.
   */
  def restoreMinimized(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
        case None => EventHandler.noOp
        case Some(oid) =>
          val ws    = s.outputs(oid).active
          val stack = ws.minimized.filter(id => ws.windows.get(id).exists(w => w.mapped && w.minimized))
          stack match
            case Nil =>
              if stack == ws.minimized then EventHandler.noOp
              else Var.set(s.updateOutput(oid)(_.updateActive(_.copy(minimized = Nil)))).unit
            case id :: rest =>
              val win = ws.windows.get(id).get
              for
                _ <- Var.set(s.updateOutput(oid)(_.updateActive(w =>
                  w.copy(windows = w.windows.add(win.copy(minimized = false)), minimized = rest))))
                _ <- Emit.value(ShellEffect.ShowWindow(id))
                _ <- Emit.value(ShellEffect.RetileOutput(oid))
                _ <- if win.floating || win.fullscreen then Emit.value(ShellEffect.RaiseWindow(id))
                     else EventHandler.noOp
                _ <- requestFocus(id)
              yield ()
    yield ()

  /**
   * Toggle maximize `mode` on the focused window (`Super+M` both,
   * `Super+Ctrl+M` vertical, `Super+Shift+M` horizontal): the
   * same mode again restores, another mode replaces it. None focused is a
   * no-op that keeps focus.
   */
  def toggleMaximizeFocused(mode: Maximize)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.activeFocusModel.focused.flatMap(id => s.activeWindowList.get(id)) match
        case Some(win) => setMaximized(win.id, if win.maximized.contains(mode) then None else Some(mode))
        case None      => EventHandler.noOp
    yield ()

  /**
   * Set the maximize mode of `id`, shared by the chords and the
   * client's `set_maximized` / `unset_maximized`. Maximizing leaves
   * fullscreen and raises the window; the retile places it
   * ([[core.layout.MaximizeLayout]]) and puts it back into the tiling when
   * cleared. Always emits [[ShellEffect.SetMaximized]], so a client request
   * that changes nothing still gets its configure. Absent or not shown: no-op.
   */
  def setMaximized(id: WindowId, target: Option[Maximize])(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.findWindow(id) match
        case None => EventHandler.noOp
        case Some((oid, wsId)) =>
          val out = s.outputs(oid)
          val ws  = out.workspaces(wsId)
          ws.windows.get(id) match
            case Some(win) if win.shown =>
              val leaveFs = target.isDefined && win.fullscreen
              val updated = win.copy(maximized = target, fullscreen = win.fullscreen && !leaveFs)
              val onActive = out.activeWorkspace == wsId
              for
                _ <- Var.set(s.updateOutput(oid)(o => o.copy(workspaces =
                  o.workspaces.updated(wsId, ws.copy(windows = ws.windows.add(updated))))))
                _ <- if leaveFs then Emit.value(ShellEffect.UnsetFullscreen(id)) else EventHandler.noOp
                _ <- Emit.value(ShellEffect.SetMaximized(id, target.isDefined))
                _ <- Emit.value(ShellEffect.RetileOutput(oid))
                _ <- if target.isDefined && onActive then Emit.value(ShellEffect.RaiseWindow(id))
                     else EventHandler.noOp
              yield ()
            case _ => EventHandler.noOp
    yield ()

  /**
   * Toggle keep-on-top on the focused window (`Super+T`, awesome `c.ontop`)
   * and move it to its new scene layer. Focus and tiling are
   * unchanged. None focused is a no-op that keeps focus.
   */
  def toggleOnTopFocused(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput.flatMap { oid =>
             val ws = s.outputs(oid).active
             ws.focus.focused.flatMap(ws.windows.get).map(oid -> _)
           } match
        case None => EventHandler.noOp
        case Some((oid, win)) =>
          val updated = win.copy(ontop = !win.ontop)
          for
            _ <- Var.set(s.updateOutput(oid)(_.updateActive(w =>
                   w.copy(windows = w.windows.add(updated)))))
            _ <- Emit.value(ShellEffect.SetStackLayer(win.id, updated.stackLayer))
          yield ()
    yield ()

  /** Request focus on a specific window. */
  def requestFocus(id: WindowId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      loc = s.findWindow(id)
      _ <- loc match
        case Some((oid, wsId)) =>
          for
            _ <- Var.set(s.updateOutput(oid) { out =>
              val ws = out.workspaces(wsId)
              val fm = ws.focus.focus(id, ws.windows)
              out.copy(workspaces = out.workspaces.updated(wsId, ws.copy(focus = fm)))
            })
            _ <- Emit.value(ShellEffect.SetKeyboardFocus(id))
          yield ()
        case None => EventHandler.noOp
    yield ()
