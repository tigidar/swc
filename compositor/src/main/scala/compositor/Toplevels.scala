package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wlroots.*
import compositor.ffi.Helpers.*

import core.windows.{WindowId, StackLayer}
import core.input.InputEvent
import core.state.{EventHandler, InputHandler}
import core.layout.WorkspaceLayout
import core.output.OutputId
import kyo.Frame

private[compositor] object Toplevels:
  import Server.*
  import Listeners.listen
  import Effects.executeEffect

  // ── XDG Toplevel handling ───────────────────────────────────────────

  val onNewToplevel: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val toplevel = data.asInstanceOf[Ptr[WlrXdgToplevel]]
      val titlePtr = helper_xdg_toplevel_get_title(toplevel)
      if titlePtr != null then
        stdio.fprintf(stdio.stderr, c"[compositor] new toplevel: %s\n", titlePtr)
      else
        stdio.fprintf(stdio.stderr, c"[compositor] new toplevel (untitled)\n")

      val xdgSurface = helper_xdg_toplevel_get_xdg_surface(toplevel)
      val sceneTree = helper_xdg_surface_create_scene_tree(stackTrees(StackLayer.Normal), xdgSurface)
      helper_scene_tree_set_data(sceneTree, toplevel.asInstanceOf[Ptr[Byte]])
      // Record the scene tree on the xdg_surface so child popups (menus,
      // right-click context menus) can parent themselves under it in onNewPopup.
      helper_xdg_surface_set_data(xdgSurface, sceneTree)

      val titleOpt = if titlePtr != null then Some(fromCString(titlePtr)) else None
      val (newState, effects, id) = EventHandler.run(config, wm)(
        InputHandler.handleNewWindow(titleOpt, optString(helper_xdg_toplevel_get_app_id(toplevel)))
      )
      commitState(newState)
      ptrMap = ptrMap + (id -> toplevel)
      sceneTreeMap = sceneTreeMap + (id -> sceneTree)
      // Before any popup of this toplevel, so popups stack above the border.
      FocusCues.onNewToplevel(id, sceneTree)

      val ctx = new IdPtr(id, toplevel)
      ctx.listeners = List(
        listen(helper_xdg_toplevel_get_surface_commit(toplevel), onToplevelSurfaceCommit, ctx),
        listen(helper_xdg_toplevel_get_map(toplevel), onToplevelMap, ctx),
        listen(helper_xdg_toplevel_get_unmap(toplevel), onToplevelUnmap, ctx),
        listen(helper_xdg_toplevel_get_destroy(toplevel), onToplevelDestroy, ctx),
        listen(helper_xdg_toplevel_get_request_move(toplevel), onRequestMove, ctx),
        listen(helper_xdg_toplevel_get_request_resize(toplevel), onRequestResize, ctx),
        listen(helper_xdg_toplevel_get_request_fullscreen(toplevel), onRequestFullscreen, ctx),
        listen(helper_xdg_toplevel_get_request_minimize(toplevel), onRequestMinimize, ctx),
        listen(helper_xdg_toplevel_get_request_maximize(toplevel), onRequestMaximize, ctx),
        listen(helper_xdg_toplevel_get_set_title(toplevel), onToplevelPropsChanged, ctx),
        listen(helper_xdg_toplevel_get_set_app_id(toplevel), onToplevelPropsChanged, ctx)
      )
      ()

  private def optString(p: CString): Option[String] =
    if p != null then Some(fromCString(p)) else None

  private class IdPtr(
    val id: WindowId,
    val ptr: Ptr[WlrXdgToplevel],
    var listeners: List[Ptr[Byte]] = Nil
  ) extends AnyRef

  // wlroots 0.19: schedule_configure requires surface->initialized.
  // The surface is initialized on first commit, so we listen for commit
  // and send the initial configure when initial_commit is true.
  private val onToplevelSurfaceCommit: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      if helper_xdg_surface_is_initial_commit(ctx.ptr) != 0 then
        // A decoration mode chosen before this commit goes in this configure.
        Decorations.onInitialCommit(ctx.id)
        val _ = helper_xdg_surface_schedule_configure(ctx.ptr)
      else Decorations.onCommit(ctx.id)

  private val onToplevelMap: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      stdio.fprintf(stdio.stderr, c"[compositor] toplevel mapped\n")
      // Assign to the output under the cursor (or first output)
      val oid = Outputs.outputIdAtCursor.getOrElse(OutputId("unknown"))
      val titleOpt = optString(helper_xdg_toplevel_get_title(ctx.ptr))
      val appIdOpt = optString(helper_xdg_toplevel_get_app_id(ctx.ptr))
      // `ui.pid` first, the claim rule runs in this map event.
      Scratch.readPidFile()
      val clientPid = Some(helper_client_pid(helper_xdg_toplevel_get_surface(ctx.ptr)).toInt).filter(_ > 0)
      val (newState, effects, _) = EventHandler.run(config, wm)(
        InputHandler.handle(InputEvent.WindowMapped(ctx.id, oid, titleOpt, appIdOpt, clientPid))
      )
      commitState(newState)
      effects.foreach(executeEffect)
      Scratch.mapped(ctx.id)
      // A set_maximized sent before the map applies now.
      if helper_xdg_toplevel_get_requested_maximized(ctx.ptr) != 0 then
        val (s2, e2, _) = EventHandler.run(config, wm)(
          InputHandler.handle(InputEvent.RequestMaximize(ctx.id, true))
        )
        commitState(s2)
        e2.foreach(executeEffect)
      Decorations.markDirty(ctx.id)

  // xdg_toplevel.set_title / set_app_id: the signals carry no
  // data, so both current values are read; an unmapped window is a no-op in core.
  private val onToplevelPropsChanged: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      val event = InputEvent.WindowPropsChanged(
        ctx.id,
        optString(helper_xdg_toplevel_get_title(ctx.ptr)),
        optString(helper_xdg_toplevel_get_app_id(ctx.ptr))
      )
      val (newState, effects, _) = EventHandler.run(config, wm)(InputHandler.handle(event))
      commitState(newState)
      effects.foreach(executeEffect)
      Decorations.markDirty(ctx.id)
      // A window rule may pick another decoration mode for the new app id.
      Decorations.onAppIdChanged(ctx.id)

  private val onToplevelUnmap: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      val (newState, effects, _) = EventHandler.run(config, wm)(
        InputHandler.handle(InputEvent.WindowUnmapped(ctx.id))
      )
      commitState(newState)
      effects.foreach(executeEffect)
      // Mapped again it starts unmaximized.
      Tiling.preMaximizeGeometry = Tiling.preMaximizeGeometry - ctx.id
      Decorations.markDirty(ctx.id)

  private val onToplevelDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      val (newState, effects, _) = EventHandler.run(config, wm)(
        InputHandler.handle(InputEvent.WindowDestroyed(ctx.id))
      )
      commitState(newState)
      effects.foreach(executeEffect)
      if lastActivatedId.contains(ctx.id) then lastActivatedId = None
      // Before ptrMap forgets it; the bar's listeners go with it.
      Decorations.onToplevelDestroy(ctx.id)
      FocusCues.forget(ctx.id)
      Scratch.forget(ctx.id)
      ptrMap = ptrMap - ctx.id
      sceneTreeMap = sceneTreeMap - ctx.id
      Tiling.preMaximizeGeometry = Tiling.preMaximizeGeometry - ctx.id
      ctx.listeners.foreach(Listeners.remove)

  // ── Client-requested fullscreen ──────────────────────────────────────

  private val onRequestFullscreen: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      val (newState, effects, _) = EventHandler.run(config, wm)(
        InputHandler.handle(InputEvent.RequestFullscreen(ctx.id))
      )
      commitState(newState)
      effects.foreach(executeEffect)

  // ── Client-requested minimize (xdg_toplevel.set_minimized) ─

  private val onRequestMinimize: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      val (newState, effects, _) = EventHandler.run(config, wm)(
        InputHandler.handle(InputEvent.RequestMinimize(ctx.id))
      )
      commitState(newState)
      effects.foreach(executeEffect)

  // ── xdg-activation-v1 request ───────────────────────────────────────

  // A client asked to activate a surface. Only toplevels we track count; the
  // core marks the window urgent unless it has keyboard focus (no focus
  // stealing), so the token is not checked.
  val onRequestActivate: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (_listener: Ptr[Byte], data: Ptr[Byte]) =>
      val toplevel = helper_xdg_activation_event_get_toplevel(data)
      ptrMap.collectFirst { case (id, p) if p == toplevel => id }.foreach { id =>
        val (newState, effects, _) = EventHandler.run(config, wm)(
          InputHandler.handle(InputEvent.RequestActivate(id))
        )
        commitState(newState)
        effects.foreach(executeEffect)
      }

  // ── Client-requested maximize (xdg_toplevel.set_maximized) ─

  private val onRequestMaximize: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      val on = helper_xdg_toplevel_get_requested_maximized(ctx.ptr) != 0
      val (newState, effects, _) = EventHandler.run(config, wm)(
        InputHandler.handle(InputEvent.RequestMaximize(ctx.id, on))
      )
      commitState(newState)
      effects.foreach(executeEffect)

  // ── Interactive move/resize ─────────────────────────────────────────

  private val onRequestMove: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      sceneTreeMap.get(ctx.id).foreach { tree =>
        val node = tree.asInstanceOf[Ptr[WlrSceneNode]]
        val event = InputEvent.RequestMove(
          ctx.id,
          helper_cursor_get_x(cursor), helper_cursor_get_y(cursor),
          helper_scene_node_get_x(node), helper_scene_node_get_y(node)
        )
        val (newState, effects, _) = EventHandler.run(config, wm)(InputHandler.handle(event))
        commitState(newState)
        effects.foreach(executeEffect)
      }

  private val onRequestResize: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[IdPtr](listener)
      val edges = helper_xdg_toplevel_request_resize_get_edges(data).toInt
      (sceneTreeMap.get(ctx.id), ptrMap.get(ctx.id)) match
        case (Some(tree), Some(toplevel)) =>
          val node = tree.asInstanceOf[Ptr[WlrSceneNode]]
          val event = InputEvent.RequestResize(
            ctx.id,
            edges,
            helper_cursor_get_x(cursor), helper_cursor_get_y(cursor),
            helper_scene_node_get_x(node), helper_scene_node_get_y(node),
            helper_xdg_toplevel_get_width(toplevel), helper_xdg_toplevel_get_height(toplevel)
          )
          val (newState, effects, _) = EventHandler.run(config, wm)(InputHandler.handle(event))
          commitState(newState)
          effects.foreach(executeEffect)
        case _ =>

  /** Activate a window's toplevel and notify the seat of keyboard focus. */
  def focusWindow(id: WindowId): Unit =
    ptrMap.get(id).foreach { toplevel =>
      lastActivatedId
        .filter(_ != id)
        .flatMap(ptrMap.get)
        .foreach(prev => helper_xdg_toplevel_set_activated(prev, 0))
      helper_xdg_toplevel_set_activated(toplevel, 1)
      lastActivatedId = Some(id)
      FocusCues.focusChanged()
      // Max layout: the focused window is the one on top.
      wm.findWindow(id).foreach { (o, w) =>
        val ws = wm.outputs(o).workspaces(w)
        WorkspaceLayout.raised(ws.layout, ws.windows, Some(id)).foreach(Tiling.raiseWindow)
      }
      val surface = helper_xdg_toplevel_get_surface(toplevel)
      keyboards.headOption.foreach { (kb, _) =>
        helper_seat_keyboard_notify_enter(seat, surface, kb)
      }
    }
