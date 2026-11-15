package core.launcher

import core.widget.{CellFont, Colour, Draw, Style, TextLayout}

/**
 * The launcher widget as draw commands — the pixel layout the
 * former `helper_launcher_render` hard-coded in C: background, 2px border,
 * a dim `>` prompt, the typed text, a 2px cursor after it, then the
 * completion dimmed. Runs are clipped one cell short of the right edge.
 */
object LauncherView:

  val Font    = CellFont.Spleen16x32
  val Padding = 32 // vertical padding total

  private val Bg     = Colour.argb(0xF0202030L) // near-black, slight alpha
  private val Fg     = Colour.argb(0xFFE0E0E0L) // light gray
  private val Border = Colour.argb(0xFF404060L)
  private val Cursor = Colour.argb(0xFFA0A0C0L)
  private val Dim    = Colour.argb(0xFF808090L) // prompt and completion

  /** Width for an output `outputW` px wide, and the fixed height. */
  def width(outputW: Int): Int = math.min(600, (outputW * 0.4).toInt)
  val Height: Int = Font.h + Padding

  def draws(text: String, completion: String, w: Int, h: Int): Vector[Draw] =
    val padX   = Font.w
    val padY   = (h - Font.h) / 2
    val limit  = w - padX
    val textX  = padX + Font.w + Font.w / 2
    val cursor = textX + text.length * Font.w + 2
    val compX  = cursor + 4
    // A code the font lacks left a blank cell in the C raster; keep that.
    def run(x: Int, s: String) = TextLayout.filter(s, Font, ' ').take(TextLayout.fit(x, limit, Font))
    Vector(
      Draw.Rect(0, 0, w, h, Bg),
      Draw.Rect(0, 0, w, 2, Border),
      Draw.Rect(0, h - 2, w, 2, Border),
      Draw.Rect(0, 0, 2, h, Border),
      Draw.Rect(w - 2, 0, 2, h, Border),
      Draw.Text(padX, padY, ">", Style(Dim)),
      Draw.Text(textX, padY, run(textX, text), Style(Fg))
    ) ++
      (if cursor + 2 < limit then Vector(Draw.Rect(cursor, padY + 4, 2, Font.h - 8, Cursor)) else Vector.empty) :+
      Draw.Text(compX, padY, run(compX, completion), Style(Dim))
