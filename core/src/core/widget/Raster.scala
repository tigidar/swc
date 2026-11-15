package core.widget

import pixfont.Blit
import pixfont.Blit.Clip

/**
 * The one raster. Walks a [[Draw]] list and calls `pixfont.Blit`
 * — one inline body over an `inline put`, instantiated for an `Array[Int]`
 * here (JVM tests, pitch = width) and for a `Ptr[Int]` in the Native-only
 * `RasterNative` (`core/src-native`). It replaces the two C loops
 * (`helper_draw_render`, `strut_draw_render_clip`) and the `DrawWire` form
 * they read; the semantics are theirs, proven byte-identical by pixfont's
 * fixtures (`RasterSpec`):
 *
 *   - a rect paints `[x, x+w) × [y, y+h)` ∩ clip; the clip is clamped to the
 *     buffer by [[clip]] before the blit (the C loops clamped it themselves);
 *   - a run places cell `c` at `x + c*font.w` (the font is a
 *     parameter, [[CellFont.Spleen16x32]] by default); a code the font lacks skips the
 *     cell (never clears it); a cell whose `gx >= clip.x1` terminates the run;
 *   - a set bit overwrites with the colour, no blend.
 */
object Raster:

  /**
   * Code points of a text run, one per `Char`. A character above `0xFF`
   * becomes `?` — the `DrawWire` one-byte rule, kept so the port draws what
   * the C loop drew; the glyph-set follow-up lifts it.
   */
  def codes(s: String): IArray[Int] =
    val out = new Array[Int](s.length)
    var i = 0
    while i < s.length do
      val ch = s.charAt(i).toInt
      out(i) = if ch <= 0xff then ch else '?'
      i += 1
    IArray.unsafeFromArray(out)

  /** Glyph codes as the wire carried them: one byte each. */
  def codes(cs: Vector[Int]): IArray[Int] =
    IArray.unsafeFromArray(cs.map(_ & 0xff).toArray)

  /** `clip` clamped to a `w × h` buffer (half-open `(x, y, x+w, y+h)` from `core.geometry.Rect`). */
  def clip(w: Int, h: Int, x: Int, y: Int, cw: Int, ch: Int): Clip =
    Clip(x, y, x + cw, y + ch).intersect(Clip.of(w, h))

  /** The shared body: `put(px, py, argb)` is beta-reduced into the blit loops; runs use `font`. */
  inline def draw(inline put: (Int, Int, Int) => Unit, clip: Clip, font: CellFont, draws: Vector[Draw]): Unit =
    val f = font.font
    var i = 0
    while i < draws.length do
      draws(i) match
        case Draw.Rect(x, y, w, h, c)   => Blit.rect(put, clip, x, y, w, h, c.value)
        case Draw.Text(x, y, s, st)     => Blit.run(put, clip, f, x, y, codes(s), st.fg.value)
        case Draw.Glyphs(x, y, cs, st)  => Blit.run(put, clip, f, x, y, codes(cs), st.fg.value)
      i += 1

  /** `Array[Int]` sink, pitch = `w`; `clip` is clamped to the buffer here. */
  def ints(px: Array[Int], w: Int, h: Int, clip: Clip, draws: Vector[Draw],
      font: CellFont = CellFont.Spleen16x32): Unit =
    val c = clip.intersect(Clip.of(w, h))
    draw((ix, iy, v) => px(iy * w + ix) = v, c, font, draws)
