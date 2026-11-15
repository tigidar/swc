package core.state

import kyo.*
import core.input.*

/**
 * Pure pointer-event interpreter.
 *
 * Owns the pointer domain that [[InputHandler.handle]] dispatches to:
 * cursor motion (with grab-aware move/resize), pointer focus enter/motion,
 * and button press/release (focus-on-click and grab release). Reads and
 * writes `cursorX/Y`, `pointerFocus`, and `grabState` on `CompositorState`
 * and emits the matching `ShellEffect`s; the keyboard domain lives next door
 * in [[KeyboardHandler]].
 */
object PointerHandler:

  type Effects = EventHandler.Effects

  def moved(e: InputEvent.PointerMoved)(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- if s.locked then lockedMotion(s, e) else s.grabState match
        case Some(grab: GrabState.Moving) =>
          for
            _ <- Var.set(s.copy(cursorX = e.cursorX, cursorY = e.cursorY))
            (x, y) = GrabState.computeMove(grab, e.cursorX, e.cursorY)
            _ <- Emit.value(ShellEffect.MoveWindow(grab.id, x, y))
          yield ()
        case Some(grab: GrabState.Resizing) =>
          for
            _ <- Var.set(s.copy(cursorX = e.cursorX, cursorY = e.cursorY))
            r = GrabState.computeResize(grab, e.cursorX, e.cursorY)
            _ <- Emit.value(ShellEffect.ResizeWindow(grab.id, r.x, r.y, r.w, r.h))
          yield ()
        case None =>
          e.focus match
            case Focus(wid, _) if ScratchHandler.shownView(s).exists(_ != wid) =>
              // The shown view has the input grabbed; no other window is entered.
              val held = s.pointerFocus.isDefined || s.pointerOnSurface
              for
                _ <- Var.set(s.copy(
                  cursorX          = e.cursorX,
                  cursorY          = e.cursorY,
                  pointerFocus     = None,
                  pointerOnSurface = false
                ))
                _ <- if held then Emit.value(ShellEffect.ClearPointerFocus).unit else EventHandler.noOp
              yield ()
            case Focus(wid, surfacePos) =>
              if s.pointerFocus.contains(wid) then
                for
                  _ <- Var.set(s.copy(cursorX = e.cursorX, cursorY = e.cursorY))
                  _ <- Emit.value(ShellEffect.PointerMotion(e.time, surfacePos.x, surfacePos.y))
                yield ()
              else
                for
                  _ <- Var.set(s.copy(
                    cursorX          = e.cursorX,
                    cursorY          = e.cursorY,
                    pointerFocus     = Some(wid),
                    pointerOnSurface = false
                  ))
                  _ <- Emit.value(ShellEffect.PointerEnter(wid, surfacePos.x, surfacePos.y))
                yield ()
            case SurfaceFocus(surfacePos) =>
              if s.pointerOnSurface then
                for
                  _ <- Var.set(s.copy(cursorX = e.cursorX, cursorY = e.cursorY))
                  _ <- Emit.value(ShellEffect.PointerMotion(e.time, surfacePos.x, surfacePos.y))
                yield ()
              else
                for
                  _ <- Var.set(s.copy(
                    cursorX          = e.cursorX,
                    cursorY          = e.cursorY,
                    pointerFocus     = None,
                    pointerOnSurface = true
                  ))
                  _ <- Emit.value(ShellEffect.SurfaceEnter(surfacePos.x, surfacePos.y))
                yield ()
            case NoFocus | BarFocus(_, _) =>
              // A title bar is no client surface — nothing reaches the client.
              for
                _ <- Var.set(s.copy(
                  cursorX          = e.cursorX,
                  cursorY          = e.cursorY,
                  pointerFocus     = None,
                  pointerOnSurface = false
                ))
                _ <- Emit.value(ShellEffect.ClearPointerFocus)
                _ <- Emit.value(ShellEffect.SetDefaultCursor)
              yield ()
    yield ()

  /** While locked the shell routes motion to the lock surfaces only. */
  private def lockedMotion(s: CompositorState, e: InputEvent.PointerMoved)(using Frame): Unit < Effects =
    for
      _ <- Var.set(s.copy(cursorX = e.cursorX, cursorY = e.cursorY, pointerFocus = None, pointerOnSurface = false))
      _ <- Emit.value(ShellEffect.LockPointerMotion(e.time))
    yield ()

  /**
   * A press with `Super` held over a window starts a move (left) or a
   * bottom-right resize (right) of it, floating it in place; that
   * press and its release stay in the compositor. Every other button event
   * goes to the client, before the focus-on-click / grab release it implies.
   */
  def button(e: InputEvent.PointerButton)(using Frame): Unit < Effects =
    for
      s0 <- Var.get[CompositorState]
      // A press on another window while shown dismisses the view first.
      _ <- (e.pressed, e.focus, ScratchHandler.shownView(s0)) match
        case (true, Focus(wid, _), Some(view)) if wid != view && !s0.locked && s0.grabState.isEmpty =>
          ScratchHandler.hideBeforePress(view)
        case _ => EventHandler.noOp
      _ <- pressedOrReleased(e)
    yield ()

  private def pressedOrReleased(e: InputEvent.PointerButton)(using Frame): Unit < Effects =
    val forward = Emit.value(ShellEffect.ForwardPointerButton(e.time, e.button, e.pressed))
    for
      s <- Var.get[CompositorState]
      _ <- (e.pressed, e.focus) match
        case _ if s.locked => forward
        case (true, BarFocus(wid, part)) if s.grabState.isEmpty => barPress(s, e, wid, part)
        case (true, Focus(wid, _)) if s.grabState.isEmpty =>
          dragGrab(s, e, wid) match
            case Some(grab) => startDrag(wid, grab, e.button)
            case None       => forward.andThen(WindowActions.requestFocus(wid))
        case (false, _) if s.dragButton.contains(e.button) =>
          Var.update[CompositorState](_.copy(grabState = None, dragButton = None)).unit
        case (false, BarFocus(_, _)) if s.grabState.isDefined => EventHandler.releaseGrab
        case (false, _) if s.grabState.isDefined => forward.andThen(EventHandler.releaseGrab)
        case (_, BarFocus(_, _))                 => EventHandler.noOp
        case _                                   => forward
    yield ()

  /**
   * The grab a press starts, if it is a `Super`-drag: `Super` held, left or
   * right button, over a known window that is neither fullscreen nor
   * maximized, whose geometry the shell passed.
   */
  def dragGrab(s: CompositorState, e: InputEvent.PointerButton, wid: core.windows.WindowId): Option[GrabState] =
    val window = s.findWindow(wid).flatMap((o, w) => s.outputs(o).workspaces(w).windows.get(wid))
    val draggable = window.exists(w => !w.fullscreen && w.maximized.isEmpty)
    if !Modifiers.stripLocks(e.modifiers).has(MouseBinding.DragModifier) || !draggable then None
    else e.window.flatMap { r =>
      if e.button == MouseBinding.BtnLeft then
        Some(GrabState.Moving(wid, e.cursorX, e.cursorY, r.x, r.y))
      else if e.button == MouseBinding.BtnRight then
        Some(GrabState.Resizing(wid, e.cursorX, e.cursorY, r.x, r.y, r.w, r.h,
          GrabState.ResizeEdge.Bottom | GrabState.ResizeEdge.Right))
      else None
    }

  /** Two left presses on one title bar at most this many ms apart toggle maximize. */
  val DoubleClickMs: Long = 400L

  /**
   * A press on a server-side title bar; never forwarded. The close
   * button sends `xdg_toplevel.close` (the client decides, nothing is
   * killed). A left press on the title focuses the window and starts the
   * same move grab as a `Super`-drag ([[startDrag]]); a second one within
   * [[DoubleClickMs]] toggles maximize instead. Other buttons only focus.
   */
  private def barPress(s: CompositorState, e: InputEvent.PointerButton, wid: core.windows.WindowId,
      part: core.windows.Decoration.Part)(using Frame): Unit < Effects =
    import core.windows.Decoration.Part
    part match
      case Part.Close =>
        Var.update[CompositorState](_.copy(lastBarClick = None))
          .andThen(Emit.value(ShellEffect.CloseWindow(wid))).unit
      case Part.Title if e.button != MouseBinding.BtnLeft =>
        WindowActions.requestFocus(wid)
      case Part.Title =>
        val window = s.findWindow(wid).flatMap((o, w) => s.outputs(o).workspaces(w).windows.get(wid))
        val double = s.lastBarClick.exists((id, t) => id == wid && e.time - t >= 0 && e.time - t <= DoubleClickMs)
        if double then
          for
            _ <- Var.update[CompositorState](_.copy(lastBarClick = None))
            _ <- WindowActions.requestFocus(wid)
            _ <- WindowActions.setMaximized(wid,
              if window.exists(_.maximized.isDefined) then None else Some(core.windows.Maximize.Both))
          yield ()
        else
          for
            _ <- Var.update[CompositorState](_.copy(lastBarClick = Some((wid, e.time))))
            _ <- barGrab(s, e, wid) match
              case Some(grab) => startDrag(wid, grab, e.button)
              case None       => WindowActions.requestFocus(wid)
          yield ()

  /** The move grab a title-bar press starts — [[dragGrab]]'s, without the modifier. */
  def barGrab(s: CompositorState, e: InputEvent.PointerButton, wid: core.windows.WindowId): Option[GrabState] =
    val window = s.findWindow(wid).flatMap((o, w) => s.outputs(o).workspaces(w).windows.get(wid))
    val draggable = window.exists(w => !w.fullscreen && w.maximized.isEmpty)
    if !draggable || e.button != MouseBinding.BtnLeft then None
    else e.window.map(r => GrabState.Moving(wid, e.cursorX, e.cursorY, r.x, r.y))

  /** Focus and raise `wid`, float it where it is, and hold `grab` until `button` is released. */
  private def startDrag(wid: core.windows.WindowId, grab: GrabState, button: Int)(using Frame): Unit < Effects =
    for
      _ <- WindowActions.requestFocus(wid)
      s <- Var.get[CompositorState]
      _ <- s.findWindow(wid) match
        case Some((oid, wsId)) =>
          val ws = s.outputs(oid).workspaces(wsId)
          ws.windows.get(wid).filterNot(_.floating) match
            case Some(win) =>
              for
                _ <- Var.set(s.updateOutput(oid)(out => out.copy(workspaces = out.workspaces.updated(wsId,
                  ws.copy(windows = ws.windows.add(win.copy(floating = true)))))))
                _ <- Emit.value(ShellEffect.RetileOutput(oid))
              yield ()
            case None => EventHandler.noOp
        case None => EventHandler.noOp
      _ <- Emit.value(ShellEffect.RaiseWindow(wid))
      _ <- Var.update[CompositorState](_.copy(grabState = Some(grab), dragButton = Some(button)))
    yield ()
