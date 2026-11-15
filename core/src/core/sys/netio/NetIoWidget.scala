package core.sys.netio

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `netio` widget — [[NetIoFormat.compact]] drawn as
 * one [[Draw.Text]], same font and colour as [[core.sys.diskio.DiskIoWidget]].
 * Off by default (design §7) — no chosen interface still renders an empty
 * string, same "widget draws nothing rather than a placeholder" shape as
 * [[NetIoFormat.compact]]'s `None` case.
 */
object NetIoWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[Option[IfRate]] = r =>
    val text = NetIoFormat.compact(r)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
