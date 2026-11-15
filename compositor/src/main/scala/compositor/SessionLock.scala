package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.*
import compositor.ffi.Helpers.*

import core.output.OutputId
import core.state.{EventHandler, SessionLockHandler, ShellEffect}
import kyo.{<, Frame}

/**
 * The ext-session-lock-v1 shell. Thin: every decision (accept a
 * lock, unlock, input gating) is [[SessionLockHandler]]'s; this wires the
 * wlroots lock objects to it and draws the cover.
 *
 * While locked, `lockTree` sits above every other scene node and holds one
 * solid rect per output (the cover) with the client's lock surfaces on top.
 * A lock client that dies takes its surfaces with it and leaves the covers.
 */
private[compositor] object SessionLock:
  import Server.*
  import Log.*

  private val CoverColor = (0.05f, 0.05f, 0.08f, 1.0f)

  private var manager: Ptr[WlrSessionLockManagerV1] = null
  private var lockTree: Ptr[WlrSceneTree] = null
  private var covers: Map[OutputId, Ptr[Byte]] = Map.empty

  /** The live lock object and its listeners; null once it is destroyed. */
  private var currentLock: Ptr[WlrSessionLockV1] = null
  private var lockListeners: List[Ptr[Byte]] = Nil

  private class SurfaceCtx(
    val lockSurface: Ptr[WlrSessionLockSurfaceV1],
    val output: Ptr[WlrOutput],
    val tree: Ptr[WlrSceneTree],
    var lastSize: (Int, Int),
    var listeners: List[Ptr[Byte]] = Nil
  )
  private var surfaces: List[SurfaceCtx] = Nil

  /** Create the global and the (disabled) lock tree; returns the new_lock listener. */
  def init(root: Ptr[WlrSceneTree]): Ptr[Byte] =
    manager = helper_session_lock_manager_create(display)
    lockTree = helper_scene_tree_create(root)
    helper_scene_node_set_enabled(lockTree.asInstanceOf[Ptr[WlrSceneNode]], 0)
    Listeners.listen(helper_session_lock_manager_get_new_lock(manager), onNewLock)

  /** Drop the lock object's listeners before teardown. */
  def shutdown(): Unit =
    lockListeners.foreach(Listeners.remove)
    lockListeners = Nil
    surfaces.foreach(_.listeners.foreach(Listeners.remove))
    surfaces = Nil

  private def runPipeline[A](pipeline: A < EventHandler.Effects)(using Frame): A =
    val (ns, effs, result) = EventHandler.run(config, wm)(pipeline)
    wm = ns
    effs.foreach(Effects.executeEffect)
    result

  // ── Lock object ─────────────────────────────────────────────────────

  private val onNewLock: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (_: Ptr[Byte], data: Ptr[Byte]) =>
      val lock = data.asInstanceOf[Ptr[WlrSessionLockV1]]
      if !runPipeline(SessionLockHandler.lock) then
        logLine("[compositor] session lock: rejected, a live lock client holds the lock")
        helper_session_lock_destroy(lock)
      else
        // A lock that replaces one whose client died: forget the dead one.
        lockListeners.foreach(Listeners.remove)
        currentLock = lock
        lockListeners = List(
          Listeners.listen(helper_session_lock_get_new_surface(lock), onNewSurface),
          Listeners.listen(helper_session_lock_get_unlock(lock), onUnlock),
          Listeners.listen(helper_session_lock_get_destroy(lock), onLockDestroy)
        )
        helper_session_lock_send_locked(lock)
        logLine(s"[compositor] session lock: locked (${covers.size} outputs covered)")

  private val onUnlock: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (_: Ptr[Byte], _: Ptr[Byte]) =>
      runPipeline(SessionLockHandler.unlock)
      logLine("[compositor] session lock: unlocked")

  private val onLockDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (_: Ptr[Byte], _: Ptr[Byte]) =>
      lockListeners.foreach(Listeners.remove)
      lockListeners = Nil
      currentLock = null
      if wm.locked then
        runPipeline(SessionLockHandler.lockClientGone)
        logLine("[compositor] session lock: lock client gone without unlock, staying locked")

  // ── Lock surfaces ───────────────────────────────────────────────────

  private val onNewSurface: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (_: Ptr[Byte], data: Ptr[Byte]) =>
      val ls = data.asInstanceOf[Ptr[WlrSessionLockSurfaceV1]]
      val output = helper_session_lock_surface_get_output(ls)
      val (w, h) = Outputs.effectiveSize(output)
      helper_session_lock_surface_configure(ls, w.toUInt, h.toUInt)
      val tree = helper_scene_subsurface_tree_create(lockTree, helper_session_lock_surface_get_surface(ls))
      helper_scene_node_set_position(tree.asInstanceOf[Ptr[WlrSceneNode]],
        helper_output_layout_get_x(outputLayout, output), helper_output_layout_get_y(outputLayout, output))
      val ctx = new SurfaceCtx(ls, output, tree, (w, h))
      surfaces = ctx :: surfaces
      ctx.listeners = List(
        Listeners.listen(helper_session_lock_surface_get_map(ls), onSurfaceMap, ctx),
        Listeners.listen(helper_session_lock_surface_get_destroy(ls), onSurfaceDestroy, ctx)
      )
      logLine(s"[compositor] session lock: surface on ${fromCString(helper_output_get_name(output))} ${w}x$h")

  /** The keyboard goes to the lock surface of the focused output, or the first one mapped. */
  private val onSurfaceMap: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _: Ptr[Byte]) =>
      val ctx = Listeners.getContext[SurfaceCtx](listener)
      val onFocusedOutput = wm.focusedOutput.flatMap(outputPtrMap.get).contains(ctx.output)
      val focused = helper_seat_keyboard_get_focused_surface(seat)
      if onFocusedOutput || helper_surface_is_lock_surface(focused) == 0 then
        keyboards.headOption.foreach { (kb, _) =>
          helper_seat_keyboard_notify_enter(seat, helper_session_lock_surface_get_surface(ctx.lockSurface), kb)
        }

  private val onSurfaceDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _: Ptr[Byte]) =>
      val ctx = Listeners.getContext[SurfaceCtx](listener)
      surfaces = surfaces.filterNot(_ eq ctx)
      ctx.listeners.foreach(Listeners.remove)

  // ── Effects ─────────────────────────────────────────────────────────

  /** `SessionLocked`: covers on, above everything; no window keeps focus. */
  def showCover(): Unit =
    val node = lockTree.asInstanceOf[Ptr[WlrSceneNode]]
    helper_scene_node_raise_to_top(node)
    helper_scene_node_set_enabled(node, 1)
    syncCovers()
    lastActivatedId.flatMap(ptrMap.get).foreach(t => helper_xdg_toplevel_set_activated(t, 0))
    lastActivatedId = None
    helper_seat_keyboard_clear_focus(seat)
    helper_seat_pointer_clear_focus(seat)

  /** `SessionUnlocked`: covers off; the pointer finds its window again. */
  def hideCover(): Unit =
    syncCovers()
    helper_scene_node_set_enabled(lockTree.asInstanceOf[Ptr[WlrSceneNode]], 0)
    helper_seat_keyboard_clear_focus(seat)
    Pointer.processMotion(0.toUInt)

  /**
   * Make the scene's covers match `SessionLockHandler.covers`: on lock,
   * unlock, and whenever an output appears, moves or goes away.
   */
  def syncCovers(): Unit =
    val want = SessionLockHandler.covers(wm)
    covers.foreach { (oid, rect) =>
      if !want.contains(oid) then helper_scene_node_destroy(rect.asInstanceOf[Ptr[WlrSceneNode]])
    }
    covers = covers.filter((oid, _) => want.contains(oid))
    for (oid, r) <- want do
      val rect = covers.getOrElse(oid, {
        val (cr, cg, cb, ca) = CoverColor
        val created = helper_scene_rect_create(lockTree, r.w, r.h, cr, cg, cb, ca)
        // Below any lock surface already in the tree.
        helper_scene_node_lower_to_bottom(created.asInstanceOf[Ptr[WlrSceneNode]])
        logLine(s"[compositor] session lock: cover on ${OutputId.value(oid)} ${r.w}x${r.h}")
        created
      })
      helper_scene_rect_set_size(rect, r.w, r.h)
      helper_scene_node_set_position(rect.asInstanceOf[Ptr[WlrSceneNode]], r.x, r.y)
      covers = covers.updated(oid, rect)
    surfaces.foreach { ctx =>
      // The output-destroy path removes a surface through its own
      // listener before this runs, so a dangling output here would be a bug
      // elsewhere — check anyway rather than reconfigure against a dead output.
      if outputPtrMap.values.exists(_ == ctx.output) then
        val size = Outputs.effectiveSize(ctx.output)
        if size != ctx.lastSize then
          val (w, h) = size
          helper_session_lock_surface_configure(ctx.lockSurface, w.toUInt, h.toUInt)
          ctx.lastSize = size
          logLine(s"[compositor] session lock: surface on ${fromCString(helper_output_get_name(ctx.output))} reconfigured ${w}x$h")
      helper_scene_node_set_position(ctx.tree.asInstanceOf[Ptr[WlrSceneNode]],
        helper_output_layout_get_x(outputLayout, ctx.output), helper_output_layout_get_y(outputLayout, ctx.output))
    }

  /** `LockPointerMotion`: the lock surface under the cursor gets it, nothing else does. */
  def pointerMotion(time: Long): Unit =
    val sx = stackalloc[CDouble]()
    val sy = stackalloc[CDouble]()
    val node = helper_scene_node_at(scene, helper_cursor_get_x(cursor), helper_cursor_get_y(cursor), sx, sy)
    val surface = if node != null then helper_scene_node_get_surface(node) else null
    if helper_surface_is_lock_surface(surface) != 0 then
      helper_seat_pointer_notify_enter(seat, surface, !sx, !sy)
      helper_seat_pointer_notify_motion(seat, time.toUInt, !sx, !sy)
    else helper_seat_pointer_clear_focus(seat)
