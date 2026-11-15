package core.state

import kyo.*
import core.windows.{WindowId, WindowState}
import core.geometry.Rect
import core.output.{OutputId, WorkspaceId}

/**
 * Pure window-lifecycle handlers.
 *
 * Allocate, map, unmap, and destroy windows inside the per-output
 * per-workspace structure, emitting the [[ShellEffect]]s the compositor
 * shell needs to mirror the change in wlroots (retile, focus, show/hide).
 */
object WindowHandler:

  /** Allocate the next WindowId. Does not assign to any output yet. */
  def createWindow(
    title: Option[String],
    appId: Option[String]
  )(using Frame): WindowId < Var[CompositorState] =
    for
      s  <- Var.get[CompositorState]
      id  = WindowId(s.nextId)
      _  <- Var.set(s.copy(nextId = s.nextId + 1))
    yield id

  /** Map a window: the scratch slot's claim first, else tile it. */
  def mapWindow(id: WindowId, outputId: OutputId, title: Option[String], appId: Option[String], clientPid: Option[Int] = None)(using Frame): Unit < EventHandler.Effects =
    ScratchHandler.claim(id, appId, clientPid).map { claimed =>
      if claimed then EventHandler.noOp else placeWindow(id, outputId, title, appId)
    }

  /** Apply window rules, add to target output/workspace, focus, retile. */
  private def placeWindow(id: WindowId, outputId: OutputId, title: Option[String], appId: Option[String])(using Frame): Unit < EventHandler.Effects =
    for
      cfg <- Env.get[CompositorConfig]
      s   <- Var.get[CompositorState]
      // Apply window rules
      rule = appId.flatMap(aid => cfg.windowRules.find(_.matches(aid)))
      targetOutput = rule.flatMap(_.output).map(OutputId(_))
        .filter(s.outputs.contains).getOrElse(outputId)
      targetWsId = rule.flatMap(_.workspace).map(WorkspaceId(_))
      isFloating = rule.flatMap(_.floating).getOrElse(false)
      follow = rule.flatMap(_.follow).getOrElse(false)
      ws = WindowState(id, mapped = true, title = title, appId = appId,
        geometry = Rect(0, 0, 0, 0), floating = isFloating)
      // A window minimized before it unmapped maps again shown; its scene node
      // is still disabled.
      wasMinimized = s.findWindow(id).flatMap((o, w) => s.outputs(o).workspaces(w).windows.get(id)).exists(_.minimized)
      // Determine which workspace to place on
      actualWsId = targetWsId.getOrElse(s.outputs.get(targetOutput).map(_.activeWorkspace).getOrElse(WorkspaceId(1)))
      _ <- Var.set(s.updateOutput(targetOutput) { out =>
        val targetWs = out.workspaces(actualWsId)
        val wl = targetWs.windows.add(ws).setMapped(id, true)
        val fm = targetWs.focus.focus(id, wl)
        out.copy(workspaces = out.workspaces.updated(actualWsId, targetWs.copy(windows = wl, focus = fm)))
      })
      s2 <- Var.get[CompositorState]
      onActiveBeforeFollow = s2.outputs.get(targetOutput).map(_.activeWorkspace).contains(actualWsId)
      // `follow` switches the target output to this window's
      // workspace, which already hides/shows/retiles/focuses it — the rest
      // of this function's own effects are only for the non-follow case.
      _ <- if follow && !onActiveBeforeFollow then WorkspaceHandler.switchWorkspaceOn(targetOutput, actualWsId)
           else
             val onActiveWorkspace = onActiveBeforeFollow
             for
               _ <- Emit.value(ShellEffect.RetileOutput(targetOutput))
               _ <- if !onActiveWorkspace then Emit.value(ShellEffect.HideWindow(id))
                    else if wasMinimized then Emit.value(ShellEffect.ShowWindow(id))
                    else ((): Unit < EventHandler.Effects)
               _ <- if isFloating && onActiveWorkspace then Emit.value(ShellEffect.RaiseWindow(id))
                    else ((): Unit < EventHandler.Effects)
               _ <- s2.outputs.get(targetOutput).flatMap(o => o.workspaces.get(actualWsId)).flatMap(_.focus.focused) match
                 case Some(fid) if onActiveWorkspace => Emit.value(ShellEffect.SetKeyboardFocus(fid))
                 case _ => EventHandler.noOp // mapped on a hidden workspace: focus stays put
             yield ()
    yield ()

  /**
   * Record the rect the shell last placed a window at: the
   * scene-node position and configured size, not re-applied. Unknown id is
   * a no-op — no `Emit`, a retile from here would be a cycle.
   */
  def updateGeometry(id: WindowId, geometry: Rect)(using Frame): Unit < Var[CompositorState] =
    Var.update[CompositorState] { s =>
      s.findWindow(id) match
        case Some((oid, wsId)) =>
          s.updateOutput(oid)(o => o.copy(workspaces = o.workspaces.updatedWith(wsId)(_.map(ws =>
            ws.copy(windows = ws.windows.get(id).fold(ws.windows)(w => ws.windows.add(w.copy(geometry = geometry))))))))
        case None => s
    }.unit

  /**
   * Record a window's current title and app id after a client change.
   * State only — no `Emit`. Window rules are a map-time
   * decision ([[mapWindow]]) and are not re-applied when the app id
   * changes. Unknown id (a change before the map, or after destroy) is a
   * no-op.
   */
  def updateProps(id: WindowId, title: Option[String], appId: Option[String])(using Frame): Unit < Var[CompositorState] =
    Var.update[CompositorState] { s =>
      s.findWindow(id) match
        case Some((oid, wsId)) =>
          s.updateOutput(oid)(o => o.copy(workspaces = o.workspaces.updatedWith(wsId)(_.map(ws =>
            ws.copy(windows = ws.windows.get(id).fold(ws.windows)(w => ws.windows.add(w.copy(title = title, appId = appId))))))))
        case None => s
    }.unit

  /** Unmap a window: clear mapped flag, transfer focus, retile. */
  def unmapWindow(id: WindowId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      _ <- ScratchHandler.windowGone(id)
      s <- Var.get[CompositorState]
      loc = s.findWindow(id)
      _ <- loc match
        case Some((oid, wsId)) =>
          for
            _ <- Var.set(s.updateOutput(oid) { out =>
              val ws = out.workspaces(wsId)
              val wl = ws.windows.setMapped(id, false)
              val fm = ws.focus.unfocus(id, wl)
              out.copy(workspaces = out.workspaces.updated(wsId, ws.copy(windows = wl, focus = fm)))
            })
            s2 <- Var.get[CompositorState]
            _ <- Emit.value(ShellEffect.RetileOutput(oid))
            _ <- transferFocus(s2, oid, wsId)
          yield ()
        case None => EventHandler.noOp
    yield ()

  /** Remove a window entirely, cancel any grab on it, and transfer focus. */
  def destroyWindow(id: WindowId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      _ <- ScratchHandler.windowGone(id)
      s <- Var.get[CompositorState]
      newGrab = s.grabState.flatMap {
        case g if g.windowId == id => None
        case g                     => Some(g)
      }
      loc = s.findWindow(id)
      _ <- loc match
        case Some((oid, wsId)) =>
          for
            // A closed window leaves the urgent order too.
            _ <- Var.set(s.copy(grabState = newGrab, urgentOrder = s.urgentOrder.filterNot(_ == id)).updateOutput(oid) { out =>
              val ws = out.workspaces(wsId)
              val wl = ws.windows.remove(id)
              // A closed window leaves the focus history.
              out.copy(workspaces = out.workspaces.updated(wsId, ws.copy(windows = wl, focus = ws.focus.unfocus(id, wl),
                minimized = ws.minimized.filterNot(_ == id))))
            })
            _ <- Emit.value(ShellEffect.RetileOutput(oid))
            s2 <- Var.get[CompositorState]
            _ <- transferFocus(s2, oid, wsId)
          yield ()
        case None =>
          Var.set(s.copy(grabState = newGrab)).unit
    yield ()

  /**
   * After a window leaves workspace `wsId` on `oid`: hand the keyboard to that
   * workspace's next focused window, or clear it when none remains. A window
   * leaving a hidden workspace does not touch focus.
   */
  private def transferFocus(s: CompositorState, oid: OutputId, wsId: WorkspaceId)(using Frame): Unit < Emit[ShellEffect] =
    s.outputs.get(oid) match
      case Some(out) if out.activeWorkspace == wsId => EventHandler.emitFocusChange(out.workspaces(wsId).focus)
      case _                                        => EventHandler.noOp
