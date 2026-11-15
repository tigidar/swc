package core.sys.radio

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `radio` widget -- [[RadioFormat.compact]] drawn as
 * one [[Draw.Text]], same font and fixed colour as [[core.sys.drm.DrmWidget]]'s.
 * Zero width unless something is blocked (design §Decided: default on).
 */
object RadioWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[(List[Kill], Adapters)] = state =>
    val (ks, adapters) = state
    val text           = RadioFormat.compact(ks, adapters)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
