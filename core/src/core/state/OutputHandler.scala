package core.state

import kyo.*
import core.geometry.Rect
import core.output.{OutputId, OutputInfo, OutputOrder}

/**
 * Pure output-lifecycle and output-focus handlers.
 *
 * Register/remove outputs (each with 9 empty workspaces), keep their
 * geometry and usable area in sync with the layer-shell arrangement, and
 * move keyboard focus between outputs (warping the cursor to follow).
 */
object OutputHandler:

  /**
   * Register a new output with 9 empty workspaces, each on the configured
   * master stack. Auto-focuses if first output.
   */
  def addOutput(id: OutputId, width: Int, height: Int, layoutX: Int, layoutY: Int)(using Frame): Unit < EventHandler.Effects =
    for
      cfg <- Env.get[CompositorConfig]
      s <- Var.get[CompositorState]
      created = OutputInfo.create(id, width, height, layoutX, layoutY)
      out = created.copy(workspaces = created.workspaces.map((w, ws) => w -> ws.copy(tilingConfig = cfg.masterStack)))
      newFocused = if s.focusedOutput.isEmpty then Some(id) else s.focusedOutput
      _ <- Var.set(s.copy(
        outputs = s.outputs + (id -> out),
        outputOrder = s.outputOrder :+ id,
        focusedOutput = newFocused
      ))
    yield ()

  /** Remove an output. Reassigns its windows to the first remaining output. */
  def removeOutput(id: OutputId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      removed = s.outputs.get(id)
      remaining = s.outputs - id
      newOrder = s.outputOrder.filterNot(_ == id)
      // Reassign all windows from removed output to first remaining output's active workspace
      newOutputs = removed match
        case None => remaining
        case Some(out) =>
          val windowIds = out.allWindows
          if windowIds.isEmpty || remaining.isEmpty then remaining
          else
            val targetId = newOrder.headOption.getOrElse(remaining.keys.head)
            val target = remaining(targetId)
            val updatedTarget = windowIds.foldLeft(target) { (t, wid) =>
              out.workspaces.values.flatMap(ws => ws.windows.get(wid)).headOption match
                case Some(ws) => t.updateActive(w => w.copy(windows = w.windows.add(ws)))
                case None => t
            }
            remaining.updated(targetId, updatedTarget)
      newFocused = if s.focusedOutput.contains(id) then newOrder.headOption else s.focusedOutput
      _ <- Var.set(s.copy(outputs = newOutputs, outputOrder = newOrder, focusedOutput = newFocused))
      _ <- Emit.value(ShellEffect.Retile)
    yield ()

  /** Update an output's usable area (after layer-shell arrangement). */
  def updateUsableArea(id: OutputId, usableArea: Rect)(using Frame): Unit < Var[CompositorState] =
    Var.update[CompositorState](s =>
      s.updateOutput(id)(out => out.copy(usableArea = usableArea))
    ).unit

  /**
   * Update an output's geometry (dimensions and layout position), e.g. after
   * wlroots re-places auto-configured outputs. Same size: the
   * usable area moves with the output. New size: the usable area resets to
   * the full output until the next layer-shell arrangement. Retiles the
   * output when anything changed; unknown or unchanged outputs are a no-op.
   */
  def updateOutputGeometry(id: OutputId, w: Int, h: Int, lx: Int, ly: Int)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.outputs.get(id) match
        case Some(out) if (out.width, out.height, out.layoutX, out.layoutY) != (w, h, lx, ly) =>
          val area =
            if (out.width, out.height) == (w, h) then
              val u = out.usableArea
              Rect(u.x + lx - out.layoutX, u.y + ly - out.layoutY, u.w, u.h)
            else Rect(lx, ly, w, h)
          for
            _ <- Var.set(s.updateOutput(id)(_.copy(width = w, height = h, layoutX = lx, layoutY = ly, usableArea = area)))
            _ <- Emit.value(ShellEffect.RetileOutput(id))
          yield ()
        case _ => ((): Unit < (Var[CompositorState] & Emit[ShellEffect]))
    yield ()

  /** Focus an output by index (0-based). Warps cursor to output center. */
  def focusOutputByIndex(index: Int)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.outputOrder.lift(index) match
        case Some(oid) => focusOutput(oid)
        case None      => EventHandler.noOp
    yield ()

  /**
   * Focus the next (`delta = 1`) or previous (`-1`) output in the spatial
   * order, wrapping (awesome `awful.screen.focus_relative`). Same
   * arrival as [[focusOutputByIndex]]. One output or none is a no-op that
   * keeps keyboard focus.
   */
  def focusOutputRelative(delta: Int)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      ordered = OutputOrder.spatial(s.outputs.values)
      n       = ordered.size
      _ <- if n <= 1 then EventHandler.noOp
           else
             val cur    = s.focusedOutput.map(ordered.indexOf).getOrElse(-1)
             val target =
               if cur < 0 then (if delta > 0 then 0 else n - 1)
               else Math.floorMod(cur + delta, n)
             focusOutput(ordered(target))
    yield ()

  /** Focus `oid`, warp the cursor to its center, focus its active window. */
  private def focusOutput(oid: OutputId)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- Var.set(s.copy(focusedOutput = Some(oid)))
      _ <- s.outputs.get(oid) match
        case Some(out) =>
          val (cx, cy) = out.center
          for
            _ <- Emit.value(ShellEffect.WarpCursor(cx, cy))
            _ <- EventHandler.emitFocusChange(out.active.focus)
          yield ()
        case None => EventHandler.noOp
    yield ()
