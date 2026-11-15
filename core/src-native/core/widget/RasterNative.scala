package core.widget

import scala.scalanative.unsafe.Ptr

import pixfont.Blit.Clip

/**
 * [[Raster]] over a raw `Ptr[Int]` — the compositor's
 * `launcher_buffer` data and strut's `wl_shm` mappings (ARGB8888, tightly
 * packed, pitch = width). Native-only (`core/src-native`); a top-level object
 * because an `object` cannot gain members from a second source directory.
 * `Ptr.update` is `@alwaysinline`, so the inner loop is a raw store.
 */
object RasterNative:
  /** `clip` is clamped to the `w × h` buffer here; a null `px` draws nothing; runs use `font`. */
  def draw(px: Ptr[Int], w: Int, h: Int, clip: Clip, draws: Vector[Draw],
      font: CellFont = CellFont.Spleen16x32): Unit =
    if px != null then
      val c = clip.intersect(Clip.of(w, h))
      Raster.draw((ix, iy, v) => px(iy * w + ix) = v, c, font, draws)
