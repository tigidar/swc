package core.sys.dev

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `audio` widget — [[DevFormat.audioCompact]] drawn
 * as one [[Draw.Text]], same font and colour as [[UsbWidget]]. Zero width
 * unless a playback substream is `RUNNING`; the shell drops the widget
 * entirely when `/proc/asound` is absent. Off by default (design §7).
 */
object AudioWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[List[PcmSub]] = states =>
    val text = DevFormat.audioCompact(states)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
