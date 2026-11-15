package core.sys.psi

import core.plugin.{Slot, SlotTheme}
import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `pressure` widget — [[PsiFormat.compact]] drawn as
 * one [[Draw.Text]], same font as [[core.sys.disk.DiskWidget]]'s but
 * coloured through the host's [[SlotTheme]] instead of a fixed colour
 * (design Decision Record, 2026-10-20): `warn` at or above 10%, `error` at
 * or above 40% — [[PsiFormat.maxSomeAvg10]], the same metric [[compact]]
 * renders — else `fg`.
 */
object PsiWidget:
  val Font: CellFont = CellFont.Spleen16x32

  private val WarnAt  = 10.0
  private val ErrorAt = 40.0

  val widget: Widget[List[Pressure]] = ps =>
    val text = PsiFormat.compact(ps)
    val fg   = SlotTheme.Default(slotFor(PsiFormat.maxSomeAvg10(ps).getOrElse(0.0)))
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(fg))))

  private def slotFor(value: Double): Slot =
    if value >= ErrorAt then Slot.Error
    else if value >= WarnAt then Slot.Warn
    else Slot.Fg
