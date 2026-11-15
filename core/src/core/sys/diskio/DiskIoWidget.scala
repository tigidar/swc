package core.sys.diskio

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `diskio` widget — [[DiskIoFormat.compact]] drawn
 * as one [[Draw.Text]], same font and colour as [[core.sys.disk.DiskWidget]].
 * Off by default (design §7) — no filtered disk still renders `io --`,
 * same "never zero width" convention as `disk`.
 */
object DiskIoWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[List[Rate]] = rates =>
    val text = DiskIoFormat.compact(rates)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
