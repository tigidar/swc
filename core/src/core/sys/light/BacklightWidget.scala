package core.sys.light

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `backlight` widget — [[LightFormat.backlightCompact]]
 * drawn as one [[Draw.Text]], same font and fixed colour as
 * [[core.sys.disk.DiskWidget]]'s. No backlight device at all (most desktops)
 * renders zero width (design §7: off by default).
 */
object BacklightWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[Option[Backlight]] = b =>
    val text = LightFormat.backlightCompact(b)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
