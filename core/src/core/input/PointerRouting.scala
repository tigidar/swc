package core.input

import core.geometry.Vec2
import core.windows.WindowId

/** The result of a pointer hit-test: which window surface (if any) the cursor is over. */
sealed trait PointerFocus

/**
 * The pointer is over a known window surface.
 *
 * @param windowId   identity of the window that owns the surface
 * @param surfacePos cursor position in surface-local coordinates
 */
case class Focus(windowId: WindowId, surfacePos: Vec2) extends PointerFocus

/**
 * The pointer is over a client surface that is no window — a layer-shell
 * surface (panel, bar). No window identity: the shell resolves the exact
 * `wlr_surface` under the cursor itself (see `Pointer.notifyPointerSurface`),
 * and wlroots re-emits `wl_pointer.enter` only on a surface change, so
 * crossing between layer surfaces needs no pure-side identity.
 */
case class SurfaceFocus(surfacePos: Vec2) extends PointerFocus

/**
 * The pointer is over a window's server-side title bar. No client
 * surface is under it: the client gets no pointer event (the shell clears
 * the seat's pointer focus), and the press acts on `part`.
 */
case class BarFocus(windowId: WindowId, part: core.windows.Decoration.Part) extends PointerFocus

/** The pointer is not over any client surface (e.g. over the desktop background). */
case object NoFocus extends PointerFocus
