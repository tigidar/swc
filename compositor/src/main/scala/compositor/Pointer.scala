package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio
import scala.scalanative.unsigned.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Helpers.*

import core.geometry.{Rect, Vec2}
import core.input.{InputEvent, Modifiers, PointerFocus, Focus, SurfaceFocus, NoFocus, BarFocus}
import core.windows.Decoration
import core.state.{EventHandler, InputHandler}
import kyo.Frame

import Server.*
import Listeners.listen
import Effects.executeEffect

private[compositor] object Pointer:

  // ── Cursor handling ─────────────────────────────────────────────────

  /** Update focused output based on current cursor position. */
  private def updateFocusedOutputFromCursor(): Unit =
    Outputs.outputIdAtCursor.foreach { oid =>
      if !wm.focusedOutput.contains(oid) then
        wm = wm.copy(focusedOutput = Some(oid))
    }

  // The hit `computePointerFocus` took, reused by the
  // `notifyPointerSurface` its own `processMotion`'s effects call at the same
  // cursor position, so a motion walks the scene once. Armed only for the
  // effects of one `processMotion` (cleared at its end): a button, warp,
  // retile or popup map always walks.
  private var hitArmed = false
  private var hitNode: Ptr[WlrSceneNode] = null
  private var hitCx = 0.0
  private var hitCy = 0.0
  private var hitSx = 0.0
  private var hitSy = 0.0

  /** Hit-test the scene graph at `(cx, cy)` and build a pure `PointerFocus`. */
  private def computePointerFocus(cx: Double, cy: Double): PointerFocus =
    val sx = stackalloc[CDouble]()
    val sy = stackalloc[CDouble]()
    val node = helper_scene_node_at(scene, cx, cy, sx, sy)
    hitNode = node; hitCx = cx; hitCy = cy; hitSx = !sx; hitSy = !sy
    if node == null then NoFocus
    else Decorations.barAt(node) match
      // A title bar; its buffer hangs off the toplevel's tree, so it
      // is checked before the walk up to the toplevel data.
      case Some((wid, width)) =>
        Decoration.hitTest(!sx, !sy, width).fold[PointerFocus](NoFocus)(part => BarFocus(wid, part))
      case None =>
        val toplevelData = helper_scene_node_get_toplevel_data(node)
        if toplevelData == null then
          // No toplevel at this node — a layer-shell surface (panel, bar) is the
          // only other scene node with a client surface; popups hang
          // off their toplevel's tree and keep resolving to Focus above.
          if helper_scene_node_get_surface(node) != null then SurfaceFocus(Vec2(!sx, !sy))
          else NoFocus
        else
          val toplevelPtr = toplevelData.asInstanceOf[Ptr[WlrXdgToplevel]]
          ptrMap.collectFirst { case (wid, ptr) if ptr == toplevelPtr => wid } match
            case Some(wid) => Focus(wid, Vec2(!sx, !sy))
            case None      => NoFocus

  /** Notify the seat of the exact wlr_surface under the cursor.
    *
    * Resolves the scene node at the current cursor position and hands the seat the
    * surface it actually belongs to — which may be an xdg-popup or subsurface, not
    * just the focused toplevel's root surface. wlroots only re-emits wl_pointer.enter
    * when the target surface changes, so calling this on every enter/motion is cheap
    * and is what lets popups (context menus, dropdowns) receive pointer input at all.
    * When `motionTime` is set, a pointer-motion is forwarded with the same
    * surface-local coordinates. Inside `processMotion` at the same cursor
    * position it reuses that motion's hit instead of walking again.
    */
  def notifyPointerSurface(motionTime: Option[Long]): Unit =
    val cx = helper_cursor_get_x(cursor)
    val cy = helper_cursor_get_y(cursor)
    val sx = stackalloc[CDouble]()
    val sy = stackalloc[CDouble]()
    val node =
      if hitArmed && cx == hitCx && cy == hitCy then
        !sx = hitSx; !sy = hitSy
        hitNode
      else helper_scene_node_at(scene, cx, cy, sx, sy)
    val surface = if node != null then helper_scene_node_get_surface(node) else null
    if surface != null then
      helper_seat_pointer_notify_enter(seat, surface, !sx, !sy)
      motionTime.foreach { t =>
        helper_seat_pointer_notify_motion(seat, t.toUInt, !sx, !sy)
      }

  def processMotion(time: UInt): Unit =
    // LOCKED pointer constraint (type 0): cursor is frozen — skip focus/motion
    // dispatch. Relative motion was already sent to the client by the caller
    // via helper_relative_pointer_send_relative_motion, which is what games
    // relying on pointer lock consume.
    if activeConstraint != null &&
       helper_pointer_constraint_get_type(activeConstraint) == 0.toUInt then
      return
    updateFocusedOutputFromCursor()
    val cx = helper_cursor_get_x(cursor)
    val cy = helper_cursor_get_y(cursor)
    val event = InputEvent.PointerMoved(cx, cy, time.toLong, computePointerFocus(cx, cy))
    val (ns, effs, _) = EventHandler.run(config, wm)(InputHandler.handle(event))
    commitState(ns)
    hitArmed = true
    effs.foreach(executeEffect)
    hitArmed = false

  val onCursorMotion: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val dx = helper_pointer_motion_get_dx(data)
      val dy = helper_pointer_motion_get_dy(data)
      val time = helper_pointer_motion_get_time(data)
      val dev = helper_pointer_motion_get_device(data)
      helper_cursor_move(cursor, dev, dx, dy)
      // Forward relative motion (raw + unaccelerated) for games
      val udx = helper_pointer_motion_get_unaccel_dx(data)
      val udy = helper_pointer_motion_get_unaccel_dy(data)
      val timeUsec = time.toLong * 1000L
      helper_relative_pointer_send_relative_motion(
        relativePointerMgr, seat, timeUsec.toULong, dx, dy, udx, udy)
      processMotion(time)

  val onCursorMotionAbsolute: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val x = helper_pointer_motion_absolute_get_x(data)
      val y = helper_pointer_motion_absolute_get_y(data)
      val time = helper_pointer_motion_absolute_get_time(data)
      val dev = helper_pointer_motion_absolute_get_device(data)
      helper_cursor_warp_absolute(cursor, dev, x, y)
      processMotion(time)

  val onCursorButton: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val button = helper_pointer_button_get_button(data)
      val state = helper_pointer_button_get_state(data)
      val time = helper_pointer_button_get_time(data)

      // The pure layer decides whether the client gets the button
      // (ShellEffect.ForwardPointerButton): a Super-drag keeps it.
      val pressed = state != 0.toUInt
      val cx = helper_cursor_get_x(cursor)
      val cy = helper_cursor_get_y(cursor)
      val focus = computePointerFocus(cx, cy)
      val window = focus match
        case Focus(_, _) | BarFocus(_, _) =>
          val wid = focus match
            case Focus(w, _)    => w
            case BarFocus(w, _) => w
            case _              => throw IllegalStateException("unreachable")
          for st <- sceneTreeMap.get(wid); toplevel <- ptrMap.get(wid) yield
            val node = st.asInstanceOf[Ptr[WlrSceneNode]]
            Rect(helper_scene_node_get_x(node), helper_scene_node_get_y(node),
              helper_xdg_toplevel_get_width(toplevel), helper_xdg_toplevel_get_height(toplevel))
        case SurfaceFocus(_) => None
        case NoFocus          => None
      val event = InputEvent.PointerButton(
        button.toInt, pressed, time.toLong, cx, cy, focus, Modifiers.from(InputDevices.seatModifiers), window
      )
      val (ns, effs, _) = EventHandler.run(config, wm)(InputHandler.handle(event))
      commitState(ns)
      effs.foreach(executeEffect)

  val onCursorAxis: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val time        = helper_pointer_axis_get_time(data)
      val orientation = helper_pointer_axis_get_orientation(data)
      val delta       = helper_pointer_axis_get_delta(data)
      val discrete    = helper_pointer_axis_get_delta_discrete(data)
      val source      = helper_pointer_axis_get_source(data)
      val relDir      = helper_pointer_axis_get_relative_direction(data)
      helper_seat_pointer_notify_axis(seat, time, orientation, delta, discrete, source, relDir)
      helper_seat_pointer_notify_frame(seat)

  val onCursorFrame: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      helper_seat_pointer_notify_frame(seat)

  val onRequestSetCursor: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val surface = helper_set_cursor_event_get_surface(data)
      val hx = helper_set_cursor_event_get_hotspot_x(data)
      val hy = helper_set_cursor_event_get_hotspot_y(data)
      helper_cursor_set_surface(cursor, surface, hx, hy)
      clientCursor = true

  val onRequestSetSelection: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val source = helper_selection_event_get_source(data)
      val serial = helper_selection_event_get_serial(data)
      helper_seat_set_selection(seat, source, serial)

  val onRequestSetPrimarySelection: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val source = helper_primary_selection_event_get_source(data)
      val serial = helper_primary_selection_event_get_serial(data)
      helper_seat_set_primary_selection(seat, source, serial)

  val onStartDrag: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val drag = data.asInstanceOf[Ptr[WlrDrag]]
      stdio.fprintf(stdio.stderr, c"[compositor] drag started\n")
      val icon = helper_drag_get_icon(drag)
      if icon != null then
        val root = helper_scene_get_tree(scene)
        helper_scene_drag_icon_create(root, icon)
        listen(helper_drag_icon_get_destroy(icon), onDragIconDestroy)
      processMotion(0.toUInt)

  private val onDragIconDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      stdio.fprintf(stdio.stderr, c"[compositor] drag icon destroyed\n")
      Listeners.remove(listener)

  val onNewConstraint: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val constraint = data.asInstanceOf[Ptr[WlrPointerConstraintV1]]
      stdio.fprintf(stdio.stderr, c"[compositor] new pointer constraint type=%d\n",
        helper_pointer_constraint_get_type(constraint))
      listen(helper_pointer_constraint_get_destroy(constraint), onConstraintDestroy)
      if activeConstraint != null then
        helper_pointer_constraint_send_deactivated(activeConstraint)
      activeConstraint = constraint
      helper_pointer_constraint_send_activated(constraint)

  private val onConstraintDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val constraint = data.asInstanceOf[Ptr[WlrPointerConstraintV1]]
      if activeConstraint == constraint then
        activeConstraint = null
      Listeners.remove(listener)

  val onSwipeBegin: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      helper_pointer_gestures_send_swipe_begin(pointerGestures, seat,
        helper_swipe_begin_get_time(data), helper_swipe_begin_get_fingers(data))

  val onSwipeUpdate: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      helper_pointer_gestures_send_swipe_update(pointerGestures, seat,
        helper_swipe_update_get_time(data),
        helper_swipe_update_get_dx(data), helper_swipe_update_get_dy(data))

  val onSwipeEnd: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      helper_pointer_gestures_send_swipe_end(pointerGestures, seat,
        helper_swipe_end_get_time(data), helper_swipe_end_get_cancelled(data))

  val onPinchBegin: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      helper_pointer_gestures_send_pinch_begin(pointerGestures, seat,
        helper_pinch_begin_get_time(data), helper_pinch_begin_get_fingers(data))

  val onPinchUpdate: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      helper_pointer_gestures_send_pinch_update(pointerGestures, seat,
        helper_pinch_update_get_time(data),
        helper_pinch_update_get_dx(data), helper_pinch_update_get_dy(data),
        helper_pinch_update_get_scale(data), helper_pinch_update_get_rotation(data))

  val onPinchEnd: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      helper_pointer_gestures_send_pinch_end(pointerGestures, seat,
        helper_pinch_end_get_time(data), helper_pinch_end_get_cancelled(data))

  val onHoldBegin: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      helper_pointer_gestures_send_hold_begin(pointerGestures, seat,
        helper_hold_begin_get_time(data), helper_hold_begin_get_fingers(data))

  val onHoldEnd: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      helper_pointer_gestures_send_hold_end(pointerGestures, seat,
        helper_hold_end_get_time(data), helper_hold_end_get_cancelled(data))
