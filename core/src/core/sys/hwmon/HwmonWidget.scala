package core.sys.hwmon

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `hwmon` widget — [[HwmonFormat.compact]] drawn as
 * one [[Draw.Text]], same font and fixed colour as [[core.sys.disk.DiskWidget]]'s
 * (no threshold to colour by, unlike [[core.sys.psi.PsiWidget]] — a fan RPM
 * has no universal warn/error line). The laptop has no fan channel, so this
 * renders zero width there (design §2 S11).
 */
object HwmonWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[List[Chip]] = chips =>
    val text = HwmonFormat.compact(chips)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
