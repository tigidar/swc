package core.sys.cpu

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `cpu` widget — [[CpuFormat.compact]] drawn as one
 * [[Draw.Text]], same font and colour as [[core.panel.Clock]]'s. Redrawing
 * only when the text changes is the reader's concern (the tick
 * loop), not this widget's — it is a pure `State => (Size, Vector[Draw])`.
 */
object CpuWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[Option[CpuUsage]] = usage =>
    val text = CpuFormat.compact(usage)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
