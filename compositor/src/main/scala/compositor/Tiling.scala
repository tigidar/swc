package compositor

import scala.scalanative.unsafe.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wlroots.*
import compositor.ffi.Helpers.*

import core.geometry.Rect
import core.windows.{Decoration, WindowId, StackLayer}
import core.layout.{LayoutKind, MasterStackLayout, MaximizeLayout, WorkspaceLayout}
import core.output.OutputId

private[compositor] object Tiling:
  import Server.*

  /** Retile all outputs. */
  def retile(): Unit =
    for (oid, _) <- wm.outputs do
      retileOutput(oid)

  /** Retile a single output based on its active workspace and its layout. */
  def retileOutput(oid: OutputId): Unit =
    wm.outputs.get(oid).foreach { outInfo =>
      val ws = outInfo.active
      val tiles = WorkspaceLayout.arrange(ws.layout, ws.tilingConfig, ws.windows, outInfo.usableArea)
      for (id, tile) <- tiles do
        // A decorated window's bar takes the top rows of its tile.
        val rect = Decorations.clientRect(id, tile)
        ptrMap.get(id).foreach { toplevel =>
          helper_xdg_toplevel_set_size(toplevel, rect.w, rect.h)
        }
        sceneTreeMap.get(id).foreach { st =>
          helper_scene_node_set_position(st.asInstanceOf[Ptr[WlrSceneNode]], rect.x, rect.y)
        }
        Effects.syncGeometry(id, rect)
      // Floating layout: a window outside the output comes to its corner.
      if ws.layout == LayoutKind.Floating then
        for id <- MasterStackLayout.tiled(ws.windows); toplevel <- ptrMap.get(id); st <- sceneTreeMap.get(id) do
          val node = st.asInstanceOf[Ptr[WlrSceneNode]]
          val current = Rect(helper_scene_node_get_x(node), helper_scene_node_get_y(node),
            helper_xdg_toplevel_get_width(toplevel), helper_xdg_toplevel_get_height(toplevel))
          // Placed with its bar, so the bar stays on the output.
          val decorated = Decorations.decorated(id)
          val outerRect = if decorated then Decoration.outer(current) else current
          val placed = WorkspaceLayout.floatingPosition(outerRect, outInfo.usableArea)
            .map(r => if decorated then Decoration.inset(r) else r)
          placed.foreach(r => helper_scene_node_set_position(node, r.x, r.y))
          Effects.syncGeometry(id, placed.fold(current)(r => Rect(r.x, r.y, current.w, current.h)))
      // Max layout: the focused window over the others.
      WorkspaceLayout.raised(ws.layout, ws.windows, ws.focus.focused).foreach(raiseWindow)
      // Maximized windows: over the tiles.
      val maxed = MaximizeLayout.arrange(ws.tilingConfig, ws.windows, outInfo.usableArea, preMaximizeGeometry, ws.layout)
      for (id, tile) <- maxed do
        val rect = Decorations.clientRect(id, tile)
        ptrMap.get(id).foreach { toplevel =>
          helper_xdg_toplevel_set_size(toplevel, rect.w, rect.h)
        }
        sceneTreeMap.get(id).foreach { st =>
          val node = st.asInstanceOf[Ptr[WlrSceneNode]]
          helper_scene_node_set_position(node, rect.x, rect.y)
          helper_scene_node_raise_to_top(node)
        }
        Effects.syncGeometry(id, rect)
      // The usable area may have moved; the shown agent view follows.
      Scratch.rearrange()
    }

  def raiseWindow(id: WindowId): Unit =
    sceneTreeMap.get(id).foreach(st => helper_scene_node_raise_to_top(st.asInstanceOf[Ptr[WlrSceneNode]]))

  /**
   * Move a window's scene tree (its popups go with it) into the
   * scene layer for `layer`; reparenting puts it on top within that layer.
   */
  def setStackLayer(id: WindowId, layer: StackLayer): Unit =
    for st <- sceneTreeMap.get(id); parent <- stackTrees.get(layer) do
      val node = st.asInstanceOf[Ptr[WlrSceneNode]]
      helper_scene_node_reparent(node, parent)
      helper_scene_node_raise_to_top(node)

  /**
   * Geometry of each maximized window when it was maximized: the
   * base of a floating window's unmaximized axis, and where it goes back to.
   */
  var preMaximizeGeometry: Map[WindowId, Rect] = Map.empty

  /**
   * Put the maximized state in the toplevel's next configure.
   * Entering records the current geometry; leaving puts a floating window
   * back there (the retile that follows re-tiles a tiled one).
   */
  def setMaximized(id: WindowId, on: Boolean): Unit =
    (ptrMap.get(id), sceneTreeMap.get(id)) match
      case (Some(toplevel), Some(st)) =>
        val node = st.asInstanceOf[Ptr[WlrSceneNode]]
        if on then
          if !preMaximizeGeometry.contains(id) then
            preMaximizeGeometry = preMaximizeGeometry + (id -> Rect(
              helper_scene_node_get_x(node), helper_scene_node_get_y(node),
              helper_xdg_toplevel_get_width(toplevel), helper_xdg_toplevel_get_height(toplevel)))
        else
          val floating = wm.findWindow(id).flatMap((o, w) => wm.outputs(o).workspaces(w).windows.get(id)).exists(_.floating)
          preMaximizeGeometry.get(id).filter(_ => floating).foreach { r =>
            helper_scene_node_set_position(node, r.x, r.y)
            helper_xdg_toplevel_set_size(toplevel, r.w, r.h)
            Effects.syncGeometry(id, r)
          }
          preMaximizeGeometry = preMaximizeGeometry - id
        val _ = helper_xdg_toplevel_set_maximized(toplevel, if on then 1 else 0)
      case _ => ()
