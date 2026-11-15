package core.widget

/**
 * Text layout over a fixed-cell grid, lifted from
 * `ChatLayout` so the compositor overlays and strut share one wrap/scroll.
 */
object TextLayout:

  /**
   * Split `text` at newlines, then wrap each line at `columns`: at the last
   * space that fits, else hard at the column. An empty line stays one row.
   */
  def wrap(text: String, columns: Int): Vector[String] =
    val width = math.max(1, columns)
    text.split("\n", -1).toVector.flatMap { line =>
      if line.isEmpty then Vector("")
      else
        val rows = Vector.newBuilder[String]
        var rest = line
        while rest.length > width do
          val cut = rest.lastIndexOf(' ', width)
          if cut > 0 then
            rows += rest.take(cut)
            rest = rest.drop(cut + 1)
          else
            rows += rest.take(width)
            rest = rest.drop(width)
        rows += rest
        rows.result()
    }

  /** The largest useful scroll offset for `lines` rows in a `rows`-row window. */
  def maxScroll(lines: Int, rows: Int): Int = math.max(0, lines - rows)

  /**
   * The `rows` rows of `lines` ending `offset` rows above the bottom (offset
   * clamped to the content); fewer when there are fewer lines.
   */
  def scroll[A](lines: Vector[A], rows: Int, offset: Int): Vector[A] =
    val r   = math.max(0, rows)
    val s   = math.min(math.max(0, offset), maxScroll(lines.length, r))
    val end = lines.length - s
    lines.slice(math.max(0, end - r), end)

  /** Every character `font` has no glyph for (controls included) becomes `replacement`. */
  def filter(text: String, font: CellFont = CellFont.Spleen16x32, replacement: Char = '?'): String =
    text.map(c => if font.has(c) then c else replacement)

  /** How many cells of `font` fit between pixel `x` and pixel `limit`. */
  def fit(x: Int, limit: Int, font: CellFont): Int = math.max(0, (limit - x) / font.w)
