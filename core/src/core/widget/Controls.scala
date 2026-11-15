package core.widget

import core.geometry.Size

/**
 * The controls a settings view is built from — a vertical list
 * with one selected row, a toggle, a choice and the [[TextField]] drawn with
 * its cursor. Each is a pure function to `(Size, Vector[Draw])` like every
 * other [[Widget]]; the owner keeps the state.
 */
object Controls:

  def toggle(on: Boolean): String = if on then "[x]" else "[ ]"

  /** A value cycled with Left/Right or Return. */
  def choice(value: String): String = s"< $value >"

  def button(label: String): String = s"[ $label ]"

  /**
   * `f` in `cols` cells, scrolled so the cursor stays visible: the text
   * from `start` on, then a 2 px bar left of the cursor's cell.
   */
  def textField(f: TextField, cols: Int, font: CellFont, style: Style, cursor: Colour): (Size, Vector[Draw]) =
    val c     = math.max(1, cols)
    val start = math.max(0, f.cursor - (c - 1))
    val shown = f.buffer.slice(start, start + c)
    (
      Size(c * font.w, font.h),
      Vector(Draw.Text(0, 0, shown, style), Draw.Rect((f.cursor - start) * font.w, 0, 2, font.h, cursor))
    )

  /**
   * Rows stacked top to bottom, `rowH` apart, each `width` wide; the
   * `selected` row (if in range) gets a `highlight` background behind its
   * draws.
   */
  def list(rows: Vector[Vector[Draw]], selected: Int, width: Int, rowH: Int, highlight: Colour): (Size, Vector[Draw]) =
    val bg = Option.when(selected >= 0 && selected < rows.length)(Draw.Rect(0, selected * rowH, width, rowH, highlight))
    (Size(width, rows.length * rowH), bg.toVector ++ rows.zipWithIndex.flatMap((r, i) => r.map(_.translate(0, i * rowH))))

  /** The row of a [[list]] under `y` (list-local); `None` above or below every row. */
  def listRowAt(y: Int, rowH: Int, rows: Int): Option[Int] =
    Option.when(y >= 0 && rowH > 0 && y / rowH < rows)(y / rowH)
