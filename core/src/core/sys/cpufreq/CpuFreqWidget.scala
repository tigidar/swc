package core.sys.cpufreq

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `cpufreq` widget — [[CpuFreqFormat.compact]]
 * drawn as one [[Draw.Text]], same font and colour as
 * [[core.panel.Clock]]'s. No policies (most VMs) → `compact` is `""` →
 * `Size(0, h)`, same zero-width precedent as [[core.sys.cpu.CpuWidget]].
 */
object CpuFreqWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[List[Policy]] = policies =>
    val text = CpuFreqFormat.compact(policies)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
