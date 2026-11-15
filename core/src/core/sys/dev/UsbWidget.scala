package core.sys.dev

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The `usb` widget — [[DevFormat.usbCompact]] over
 * `(devices, added this poll)` drawn as one [[Draw.Text]], same font and
 * colour as [[core.sys.radio.RadioWidget]]. Zero width with no peripheral;
 * off by default (design §7).
 */
object UsbWidget:
  val Font: CellFont = CellFont.Spleen16x32
  private val Fg     = Colour.argb(0xFFCDD6F4L)

  val widget: Widget[(List[UsbDev], List[UsbDev])] = state =>
    val (devs, added) = state
    val text          = DevFormat.usbCompact(devs, added)
    (Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(Fg))))
