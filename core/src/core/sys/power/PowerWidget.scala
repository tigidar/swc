package core.sys.power

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `power` widget -- [[PowerFormat.compact]] drawn as
 * one [[Draw.Text]], same font and fixed colour as [[core.sys.hwmon.HwmonWidget]]'s
 * (no universal warn/error threshold for a watts draw, unlike
 * [[core.sys.psi.PsiWidget]]'s pressure percentage). Off by default; its
 * compact overlaps the battery widget (design §7).
 */
object PowerWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[List[Supply]] = ss =>
    val text = PowerFormat.compact(ss)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
