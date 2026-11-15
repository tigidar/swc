package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Helpers.*

import core.geometry.Rect
import core.input.InputEvent
import core.state.{EventHandler, InputHandler}
import kyo.Frame

private[compositor] object LayerShell:
  import Server.*
  import Listeners.listen
  import Effects.executeEffect

  class LayerCtx(
    val sceneSurface: Ptr[WlrSceneLayerSurfaceV1],
    val layerSurface: Ptr[WlrLayerSurfaceV1],
    var currentLayer: Int,
    var listeners: List[Ptr[Byte]] = Nil
  )
  var layerSurfaceCtxs: List[LayerCtx] = Nil

  // ── Layer shell handling ────────────────────────────────────────────

  val onNewLayerSurface: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val surface = data.asInstanceOf[Ptr[WlrLayerSurfaceV1]]
      val ns = helper_layer_surface_get_namespace(surface)
      if ns != null then
        stdio.fprintf(stdio.stderr, c"[layer-shell] new surface: %s\n", ns)
      else
        stdio.fprintf(stdio.stderr, c"[layer-shell] new surface (unnamed)\n")

      if helper_layer_surface_get_output(surface) == null then
        if outputCtxs.nonEmpty then
          helper_layer_surface_set_output(surface, outputCtxs.head.output)
        else
          stdio.fprintf(stdio.stderr, c"[layer-shell] no output available, closing\n")

      if helper_layer_surface_get_output(surface) != null then
        val layer = helper_layer_surface_get_pending_layer(surface).toInt
        val parentTree = if layer >= 0 && layer <= 3 then layerTrees(layerIndex(layer)) else layerTrees(2)
        val sceneSurface = helper_scene_layer_surface_create(parentTree, surface)

        val ctx = new LayerCtx(sceneSurface, surface, layer)
        layerSurfaceCtxs = ctx :: layerSurfaceCtxs

        ctx.listeners = List(
          listen(helper_layer_surface_get_surface_commit(surface), onLayerSurfaceCommit, ctx),
          listen(helper_layer_surface_get_destroy(surface), onLayerSurfaceDestroy, ctx)
        )
      ()

  private def layerIndex(layer: Int): Int = layer match
    case 0 => 0; case 1 => 1; case 2 => 2; case 3 => 3; case _ => 2

  private val onLayerSurfaceCommit: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[LayerCtx](listener)
      val newLayer = helper_layer_surface_get_layer(ctx.layerSurface).toInt
      if newLayer != ctx.currentLayer then
        val tree = helper_scene_layer_surface_get_tree(ctx.sceneSurface)
        helper_scene_node_reparent(tree.asInstanceOf[Ptr[WlrSceneNode]], layerTrees(layerIndex(newLayer)))
        ctx.currentLayer = newLayer
      arrangeAllLayers()
      Tiling.retile()

  private val onLayerSurfaceDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[LayerCtx](listener)
      val ns = helper_layer_surface_get_namespace(ctx.layerSurface)
      if ns != null then
        stdio.fprintf(stdio.stderr, c"[layer-shell] surface destroyed: %s\n", ns)
      layerSurfaceCtxs = layerSurfaceCtxs.filterNot(_ eq ctx)
      ctx.listeners.foreach(Listeners.remove)
      arrangeAllLayers()
      Tiling.retile()

  /** Two-pass layer arrangement per-output. Updates pure state usable area. */
  def arrangeAllLayers(): Unit =
    for octx <- outputCtxs do
      val oidOpt = Outputs.outputIdFromPtr(octx.output)
      val outInfo = oidOpt.flatMap(wm.outputs.get)
      outInfo.foreach { out =>
        val lx = out.layoutX; val ly = out.layoutY
        val ux = stackalloc[CInt](); !ux = lx
        val uy = stackalloc[CInt](); !uy = ly
        val uw = stackalloc[CInt](); !uw = out.width
        val uh = stackalloc[CInt](); !uh = out.height

        val surfacesForOutput = layerSurfaceCtxs.filter { lctx =>
          helper_layer_surface_get_output(lctx.layerSurface) == octx.output
        }

        for lctx <- surfacesForOutput do
          if helper_layer_surface_get_exclusive_zone(lctx.layerSurface) > 0 then
            helper_scene_layer_surface_configure(lctx.sceneSurface,
              lx, ly, out.width, out.height, ux, uy, uw, uh)

        for lctx <- surfacesForOutput do
          if helper_layer_surface_get_exclusive_zone(lctx.layerSurface) <= 0 then
            helper_scene_layer_surface_configure(lctx.sceneSurface,
              lx, ly, out.width, out.height, ux, uy, uw, uh)

        val usableArea = Rect(!ux, !uy, !uw, !uh)
        // Sync usable area back to pure state via InputHandler
        oidOpt.foreach { oid =>
          val (ns, effs, _) = EventHandler.run(config, wm)(
            InputHandler.handle(InputEvent.UsableAreaChanged(oid, usableArea))
          )
          commitState(ns)
          effs.foreach(executeEffect)
        }
      }
