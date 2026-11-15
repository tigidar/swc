package core.sys.system

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `system` widget -- [[SystemFormat.compact]] drawn
 * as one [[Draw.Text]], same font and fixed colour as
 * [[core.sys.radio.RadioWidget]]'s. Zero width when uptime is absent
 * (design §7: off by default, static or popup-only data).
 */
object SystemWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[SystemInfo] = info =>
    val text = SystemFormat.compact(info)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
