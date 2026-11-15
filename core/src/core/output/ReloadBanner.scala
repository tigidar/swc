package core.output

import core.text.Sanitize
import core.widget.{CellFont, Colour, Draw, Style, TextLayout}
import swc.ipc.{Err, IpcResponse}

/**
 * The banner `Super+Ctrl+R` shows for 5 s — [[ConfigReload.reply]]
 * as one line of text on one of two opaque backgrounds, so a VM check can count
 * the pixels. The half-size font: a rejected file's message opens with its
 * path, and `Spleen16x32` on a 1280 px output cuts it inside that path.
 */
object ReloadBanner:

  val Font   = CellFont.Spleen8x16
  val Height = Font.h + 16
  val ShowMs = 5000
  /** The banner's gap under the output's top edge. */
  val TopGap = 8

  val OkBackground    = Colour.argb(0xFF1B5E20L)
  val ErrorBackground = Colour.argb(0xFF8B1A1AL)
  private val Fg      = Colour.argb(0xFFFFFFFFL)

  /** Width for an output `outputW` px wide. */
  def width(outputW: Int): Int = math.min(1200, (outputW * 0.8).toInt)

  /** The whole line: a line break becomes a space, the rest of [[Sanitize.isControl]] drops. */
  def text(reply: IpcResponse): String =
    val message = reply match
      case Err(m) => m
      case _      => "ok"
    "reload-config: " + message.replace('\n', ' ').replace('\r', ' ').filterNot(c => Sanitize.isControl(c.toInt))

  def background(reply: IpcResponse): Colour = reply match
    case Err(_) => ErrorBackground
    case _      => OkBackground

  /** The background and the line, cut one cell short of each side; a code the font lacks leaves a blank cell. */
  def draws(reply: IpcResponse, w: Int): Vector[Draw] =
    val padX = Font.w
    val line = TextLayout.filter(text(reply), Font, ' ').take(TextLayout.fit(padX, w - padX, Font))
    Vector(
      Draw.Rect(0, 0, w, Height, background(reply)),
      Draw.Text(padX, (Height - Font.h) / 2, line, Style(Fg))
    )
