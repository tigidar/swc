package core.widget

/**
 * A fixed-size 1-bit icon — one `Int` per row, MSB leftmost (the
 * [[CellFont]] row convention `pixfont.Blit.run` tests with `top >>> col`),
 * so an icon bitmap reads exactly like a font glyph row with no font behind
 * it. Pure data: no change to [[Raster]], no new [[Draw]] command — an icon
 * still renders as plain [[Draw.Rect]]s, so the plugin ABI is
 * untouched.
 */
final case class Icon(w: Int, h: Int, rows: IArray[Int])

object Icon:
  /**
   * `icon`'s set bits as `colour`, at `(x, y)`, each pixel a `scale × scale`
   * block (`scale >= 1`). Horizontal runs of set bits within one icon row
   * merge into a single [[Draw.Rect]] — never across rows, so two touching
   * rows are always two rects; still one blit per run under [[Raster]].
   */
  def draws(icon: Icon, x: Int, y: Int, scale: Int, colour: Colour): Vector[Draw] =
    require(scale >= 1, s"scale must be >= 1, got $scale")
    val top = 1 << (icon.w - 1)
    val out = Vector.newBuilder[Draw]
    var row = 0
    while row < icon.h do
      val bits = icon.rows(row)
      var col = 0
      while col < icon.w do
        if (bits & (top >>> col)) != 0 then
          val start = col
          while col < icon.w && (bits & (top >>> col)) != 0 do col += 1
          out += Draw.Rect(x + start * scale, y + row * scale, (col - start) * scale, scale, colour)
        else
          col += 1
      row += 1
    out.result()

  /** The scale that fits `icon` to `font`'s cell height, never below 1. */
  def scaleFor(icon: Icon, font: CellFont): Int = math.max(1, font.h / icon.h)
