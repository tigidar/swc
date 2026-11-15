package core.sys.disk

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `disk` widget — [[DiskFormat.compact]] drawn as
 * one [[Draw.Text]], same font and colour as [[core.panel.Clock]]'s. No
 * filtered mount (statvfs unavailable everywhere) still renders `disk --`,
 * never zero width — unlike `cpufreq`/`cpu`, a machine with no readable
 * local filesystem is not the expected case this widget degrades to.
 */
object DiskWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[List[Usage]] = usages =>
    val text = DiskFormat.compact(usages)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
