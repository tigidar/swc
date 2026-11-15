package core.sys.drm

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `display` widget — [[DrmFormat.compact]] drawn as
 * one [[Draw.Text]], same font and fixed colour as [[core.sys.hwmon.HwmonWidget]]'s
 * (no threshold to colour by). Off by default (design §7), so it renders
 * zero width until a config ticket turns it on.
 */
object DrmWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[List[Connector]] = cs =>
    val text = DrmFormat.compact(cs)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
