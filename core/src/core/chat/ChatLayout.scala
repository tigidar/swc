package core.chat

import core.widget.{CellFont, Colour, Draw, Style, TextLayout}

/**
 * The overlay's text grid, computed in pure code; the C side only
 * rasters the draw list it is given. [[Columns]] x [[Rows]] cells of Spleen
 * 16x32; the last row is the prompt. Wrap and scroll are
 * [[core.widget.TextLayout]]'s.
 */
object ChatLayout:

  val Columns = 80
  val Rows    = 24
  val Prompt  = "> "
  val Font    = CellFont.Spleen16x32

  /** The overlay's pixel size. */
  val Width  = Columns * Font.w
  val Height = Rows * Font.h

  private val Background = Colour.argb(0xF0202030L) // the launcher's background

  def colour(role: ChatRole): Colour = role match
    case ChatRole.User  => Colour.argb(0xFFE0E0E0L)
    case ChatRole.Agent => Colour.argb(0xFFA0D0A0L)
    case ChatRole.Tool  => Colour.argb(0xFF80A0C0L)
    case ChatRole.Error => Colour.argb(0xFFE08080L)

  /**
   * Agent text is untrusted. [[core.text.Sanitize.isControl]]'s set
   * (a model can emit escape sequences, DEL, C1) is dropped before wrapping
   * and rastering, except `\n`, which still breaks the line.
   */
  def sanitize(text: String): String = text.filter(c => c == '\n' || !core.text.Sanitize.isControl(c.toInt))

  /** Every transcript line, [[sanitize]]d and wrapped at `columns`, keeping its role. */
  def wrapAll(lines: Vector[ChatLine], columns: Int): Vector[ChatLine] =
    lines.flatMap(l => TextLayout.wrap(sanitize(l.text), columns).map(ChatLine(l.role, _)))

  /**
   * The full overlay, top to bottom: exactly `rows` rows, the transcript
   * bottom-anchored above the prompt row (`> ` + input, its tail when longer
   * than a row). Padding rows are empty `User` rows. Non-ASCII rasters as `?`.
   */
  def render(state: ChatState, columns: Int = Columns, rows: Int = Rows): Vector[ChatLine] =
    val body   = TranscriptRender.rows(state, columns, rows - 1, state.scroll, Set.empty).map(r => ChatLine(r.role, r.text))
    val prompt = (Prompt + state.input).takeRight(columns)
    val pad    = Vector.fill(rows - 1 - body.length)(ChatLine(ChatRole.User, ""))
    (pad ++ body :+ ChatLine(ChatRole.User, prompt)).map(l => l.copy(text = TextLayout.filter(l.text, Font)))

  /** The overlay as draw commands — background, then one text run per row. */
  def draws(state: ChatState): Vector[Draw] =
    Draw.Rect(0, 0, Width, Height, Background) +:
      render(state).zipWithIndex.map { (row, i) =>
        Draw.Text(0, i * Font.h, row.text, Style(colour(row.role)))
      }
