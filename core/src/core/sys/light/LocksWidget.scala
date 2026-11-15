package core.sys.light

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `locks` widget — [[LightFormat.locksCompact]] drawn
 * as one [[Draw.Text]], same font and fixed colour as
 * [[core.sys.disk.DiskWidget]]'s. No lock on renders zero width (design §7:
 * on by default, costs nothing idle).
 */
object LocksWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[List[Led]] = ls =>
    val text = LightFormat.locksCompact(ls)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
