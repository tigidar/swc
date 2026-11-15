package strutlib

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.stdio

import core.geometry.Size
import core.panel.{Edge, Panel, PanelConfig, PanelLayer}
import strutlib.ffi.Strut.*

/**
 * The kind of surface a strutlib client maps (agentica-window design §1).
 * `Layer` is the layer-shell surface the panel docks with; `Toplevel` is an
 * xdg-shell window, tiled by swc like any client.
 */
enum Surface:
  /** A `zwlr_layer_surface_v1` anchored to `edge`; `keyboardInteractivity` 0 none, 1 exclusive, 2 on_demand. */
  case Layer(edge: Edge, thickness: Int, layer: PanelLayer, keyboardInteractivity: Int)
  /** An `xdg_toplevel` with `app_id`/title set before the first commit; `minSize` 0x0 = no minimum. */
  case Toplevel(appId: String, title: String, minSize: Size)

object Surface:

  /** The shim's surface ids: the panel, the detail popup, the config popup. */
  final val PanelSurface  = 0
  final val DetailSurface = 1
  final val ConfigSurface = 2
  /** The toplevel (`TOPLEVEL_SURFACE` in the shim). */
  final val ToplevelSurface = 3

  /** A toplevel's logical size when the compositor leaves it to the client (0 on an axis) — design §4. */
  val ToplevelDefault: Size = Size(1280, 800)

  /** The size to allocate for a configure of `configured`: the default on a 0 axis, never under `min`. */
  def toplevelSize(configured: Size, min: Size): Size =
    val w = if configured.w > 0 then configured.w else ToplevelDefault.w
    val h = if configured.h > 0 then configured.h else ToplevelDefault.h
    Size(math.max(w, min.w), math.max(h, min.h))

  /**
   * Create `s` with exclusive zone `exclusive` and namespace `ns`, waiting for
   * the compositor's first configure. Placement comes from `core.panel.Panel`.
   * 0 = ok (the `strut_create_panel` return code). A `Toplevel` ignores
   * `exclusive` and `ns`: `helper_toplevel_create`, app id, title, then the
   * bufferless initial commit; its code, or -4 when no configure arrived.
   * The configure stays pending — the first [[Toplevel.sync]] acks it.
   */
  def create(s: Surface, exclusive: Int, ns: CString): CInt = s match
    case Toplevel(appId, title, min) =>
      val rc = helper_toplevel_create(min.w, min.h)
      if rc != 0 then rc
      else
        Zone:
          helper_toplevel_set_app_id(toCString(appId))
          helper_toplevel_set_title(toCString(title))
        if helper_toplevel_commit_initial() == 0 then 0 else -4
    case Layer(edge, thickness, layer, kbd) =>
      val anchor    = Panel.anchorMask(edge)
      val requested = Panel.requestedSize(PanelConfig(edge, thickness, layer))
      strut_create_panel(layer.wire.toUInt, anchor.toUInt, exclusive, requested.w, requested.h, kbd.toUInt, ns)

  /** The toplevel's per-iteration state from the shim. */
  object Toplevel:

    /**
     * Call once per loop iteration (`runLoop`'s `onDispatched`): ack a
     * pending configure, reallocate both buffers when the size or the
     * output scale changed. `true` = the window needs a repaint (a
     * configure or a new buffer pair). A released buffer is no reason to
     * paint (each commit releases the other buffer): it only wakes
     * the loop, and a caller whose frame was skipped is still dirty and
     * retries. -1 from the alloc → `fail`.
     */
    def sync(min: Size): Boolean =
      val pending = helper_toplevel_pending()
      var repaint = false
      var realloc = (pending & 2) != 0 || helper_toplevel_buffer_width() == 0
      if (pending & 1) != 0 then
        if helper_toplevel_ack() == 1 then realloc = true
        repaint = true
      if realloc then
        val sz = toplevelSize(Size(helper_toplevel_width(), helper_toplevel_height()), min)
        if helper_toplevel_alloc(sz.w, sz.h) != 0 then fail(c"failed to allocate the toplevel's shm buffers")
        repaint = true
      repaint

    /** The buffers' device size. */
    def bufferSize: Size = Size(helper_toplevel_buffer_width(), helper_toplevel_buffer_height())

    /**
     * Raster `draws` (device pixels) into a released buffer and commit it.
     * `false` = both buffers are still held: nothing drawn, retry on the
     * next release. Text runs use `font`.
     */
    def present(draws: Vector[core.widget.Draw], font: core.widget.CellFont = core.widget.CellFont.Spleen16x32): Boolean =
      if helper_toplevel_acquire() == null then false
      else
        val sz = bufferSize
        Paint.raster(draws, ToplevelSurface, core.geometry.Rect(0, 0, sz.w, sz.h), font)
        helper_toplevel_present()
        true

    /**
     * A released buffer's index in the pair, -1 when both are held. It stays
     * acquired until a `present`, so asking again gives the same one.
     */
    def acquire(): Int =
      if helper_toplevel_acquire() == null then -1 else helper_toplevel_acquired()

    /**
     * Raster only the `draws` that meet `rects` (device pixels, inside the buffer),
     * each rect its own clip, damage each and commit once. `false` = both buffers held, as
     * the full form. The buffer keeps what it held outside `rects`: the caller's
     * `core.widget.BufferAge` is what makes that current.
     */
    def present(draws: Vector[core.widget.Draw], font: core.widget.CellFont, rects: Vector[core.geometry.Rect]): Boolean =
      if helper_toplevel_acquire() == null then false
      else
        rects.foreach { r =>
          Paint.raster(draws.filter(d => bounds(d, font).intersect(r).isDefined), ToplevelSurface, r, font)
          helper_toplevel_present_damage(r.x, r.y, r.w, r.h)
        }
        helper_toplevel_commit()
        true

    /** The pixels a draw can touch: a run is one `font` cell per element. */
    private def bounds(d: core.widget.Draw, font: core.widget.CellFont): core.geometry.Rect = d match
      case core.widget.Draw.Rect(x, y, w, h, _)    => core.geometry.Rect(x, y, w, h)
      case core.widget.Draw.Text(x, y, s, _)       => core.geometry.Rect(x, y, s.length * font.w, font.h)
      case core.widget.Draw.Glyphs(x, y, codes, _) => core.geometry.Rect(x, y, codes.length * font.w, font.h)

  def fail(msg: CString): Nothing =
    stdio.fprintf(stdio.stderr, c"strut: %s\n", msg)
    strut_finish()
    System.exit(1)
    throw new RuntimeException("unreachable")
