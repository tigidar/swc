package strutlib

import scala.scalanative.unsafe.*

import core.geometry.{Rect, Size}
import core.panel.{PanelConfig, PanelState, PanelTarget, PanelView}
import core.widget.{CellFont, Draw, RasterNative}
import pixfont.Blit.Clip
import strutlib.ffi.Strut.*
import strutlib.Surface.{PanelSurface, ToplevelSurface}

/** `core.widget` draws into a surface's `wl_shm` buffer, moved out of `strut.Main`. */
object Paint:

  /** Paint the panel (background, accent stripe, widgets) from `PanelView`'s draw list. */
  def paint(cfg: PanelConfig, buf: Size, state: PanelState, hover: Option[PanelTarget]): Unit =
    if strut_pixels() != null then
      raster(PanelView.draws(cfg.edge, buf, state, hover), PanelSurface, Rect(0, 0, buf.w, buf.h))

  /**
   * Raster `draws` into `surface`'s shm buffer (0 the panel, 1/2 a
   * popup, 3 the toplevel's acquired buffer) through `core.widget.RasterNative` (pixfont), writing only inside
   * `clip` ∩ the buffer. An unmapped surface (null pixels) draws nothing, as
   * the C `strut_draw_render_clip` did. Text runs use `font`.
   */
  def raster(draws: Vector[Draw], surface: Int, clip: Rect, font: CellFont = CellFont.Spleen16x32): Unit =
    val (px, bw, bh) =
      if surface == PanelSurface then (strut_pixels(), strut_buffer_width(), strut_buffer_height())
      else if surface == ToplevelSurface then
        (helper_toplevel_pixels(), helper_toplevel_buffer_width(), helper_toplevel_buffer_height())
      else (strut_popup_pixels(surface), strut_popup_width(surface), strut_popup_height(surface))
    RasterNative.draw(px.asInstanceOf[Ptr[Int]], bw, bh, Clip(clip.x, clip.y, clip.x + clip.w, clip.y + clip.h), draws, font)
