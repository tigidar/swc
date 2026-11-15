package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Helpers.*

import core.layout.PopupPlacement

private[compositor] object Popups:
  import Server.*
  import Listeners.listen

  private class PopupCtx(
    val popup: Ptr[WlrXdgPopup],
    var listeners: List[Ptr[Byte]] = Nil
  ) extends AnyRef
  // Keeps each PopupCtx reachable for the lifetime of its listeners (the GC
  // cannot see the raw pointer wlroots holds), mirroring layerSurfaceCtxs.
  private var popupCtxs: List[PopupCtx] = Nil

  // A client created an xdg_popup (menu, dropdown, right-click context menu).
  // Two things are required, and doing only the first is the classic silent
  // failure: (1) graft it into the scene graph under its parent surface's tree
  // so it renders and the cursor hit-test (computePointerFocus /
  // notifyPointerSurface) can resolve it for pointer input; (2) answer its
  // initial commit with a configure, or the client may never attach a buffer
  // (xdg-shell) and the popup never maps — a scene node with nothing in it.
  // wlroots manages the popup grab (dismiss-on-outside-click) and destroys the
  // popup scene tree with the surface, so the only bookkeeping here is our own
  // listeners.
  val onNewPopup: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val popup = data.asInstanceOf[Ptr[WlrXdgPopup]]
      if helper_scene_xdg_popup_create(popup) == null then
        stdio.fprintf(stdio.stderr, c"[compositor] popup has no parent scene tree, not grafted\n")
      val ctx = new PopupCtx(popup)
      popupCtxs = ctx :: popupCtxs
      ctx.listeners = List(
        listen(helper_xdg_popup_get_surface_commit(popup), onPopupSurfaceCommit, ctx),
        listen(helper_xdg_popup_get_surface_map(popup), onPopupMap, ctx),
        listen(helper_xdg_popup_get_reposition(popup), onPopupReposition, ctx),
        // The popup's own destroy, not the surface's: wlroots tears the role
        // object down first and asserts nothing is still listening on
        // reposition by then, while the wl_surface can outlive it.
        listen(helper_xdg_popup_get_destroy(popup), onPopupDestroy, ctx)
      )
      ()

  // wlroots 0.19 sends no configure of its own: schedule one on the initial
  // commit (once the surface is initialized), exactly as onToplevelSurfaceCommit
  // does. Without this, right-click menus and app menus never appear.
  //
  // Unconstrain first so the very first configure the client sees
  // already carries an on-screen position — a popup that is repositioned only
  // after it maps visibly jumps.
  private val onPopupSurfaceCommit: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[PopupCtx](listener)
      if helper_xdg_popup_is_initial_commit(ctx.popup) != 0 then
        unconstrainPopup(ctx.popup)
        // Kept even though unconstrainPopup usually configures as a side
        // effect: a popup whose root toplevel cannot be resolved would
        // otherwise never be configured at all, and never map.
        helper_xdg_popup_schedule_configure(ctx.popup)
        ()

  // A client may re-run the positioner on an existing popup (a submenu that
  // grew, a menu re-anchored after a scroll). The new position is unconstrained
  // against the same box; wlroots configures the popup as part of this.
  private val onPopupReposition: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[PopupCtx](listener)
      unconstrainPopup(ctx.popup)
      helper_xdg_popup_schedule_configure(ctx.popup)
      ()

  /**
   * Confine a popup to the usable area of the output its root toplevel is on,
   * so a menu opened near a screen edge slides or flips back on-screen instead
   * of being clipped. The client positions in parent-surface coordinates and
   * cannot see the output, so only the compositor can do this.
   *
   * Geometry is decided by the pure `PopupPlacement`; the shell only supplies
   * the toplevel's scene position and applies the result.
   */
  private def unconstrainPopup(popup: Ptr[WlrXdgPopup]): Unit =
    val root = helper_xdg_popup_get_root_toplevel(popup)
    if root != null then
      val lx = stackalloc[CInt]()
      val ly = stackalloc[CInt]()
      if helper_xdg_toplevel_scene_coords(root, lx, ly) != 0 then
        PopupPlacement
          .unconstrainBox(!lx, !ly, wm.outputs.values)
          .foreach(box => helper_xdg_popup_unconstrain(popup, box.x, box.y, box.w, box.h))

  // Logged because a mapped popup is the only externally observable proof that
  // the configure above was sent and honoured — the VM regression test asserts
  // on this line.
  private val onPopupMap: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      stdio.fprintf(stdio.stderr, c"[compositor] popup mapped\n")
      ()

  private val onPopupDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val ctx = Listeners.getContext[PopupCtx](listener)
      popupCtxs = popupCtxs.filterNot(_ eq ctx)
      ctx.listeners.foreach(Listeners.remove)
