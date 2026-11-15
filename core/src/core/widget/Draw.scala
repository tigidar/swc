package core.widget

import core.geometry.Size

/** ARGB8888, the pixel format of every raster that consumes [[Draw]]. */
opaque type Colour = Int

object Colour:
  def argb(v: Long): Colour = v.toInt

  extension (c: Colour) def value: Int = c

/** How a text run is drawn. Foreground only: no styling language. */
final case class Style(fg: Colour)

/**
 * The draw-command list every raster consumes — [[Raster]] over
 * the compositor's `launcher_buffer`, strut's `wl_shm` buffers and the
 * WASM plugin ABI. Pixel coordinates relative to the buffer's
 * top-left; rasters clip at its edges. Text and glyph runs advance one
 * [[CellFont]] cell per element; a code the font lacks leaves its cell blank.
 */
enum Draw:
  /** Characters mapped through the font's encoding (Spleen: Latin-1 code points). */
  case Text(x: Int, y: Int, s: String, style: Style)
  case Rect(x: Int, y: Int, w: Int, h: Int, colour: Colour)
  /** Raw font glyph codes (0–255), for symbols that are not characters. */
  case Glyphs(x: Int, y: Int, codes: Vector[Int], style: Style)

  def translate(dx: Int, dy: Int): Draw = this match
    case t: Text   => t.copy(x = t.x + dx, y = t.y + dy)
    case r: Rect   => r.copy(x = r.x + dx, y = r.y + dy)
    case g: Glyphs => g.copy(x = g.x + dx, y = g.y + dy)

/**
 * A widget: its state to its size and draw commands, and nothing else — no
 * retained tree, no callbacks. Input goes through [[WidgetInput]] and the
 * widget's own state machine (e.g. [[TextField]]).
 */
type Widget[S] = S => (Size, Vector[Draw])

/**
 * Grid metrics of a fixed-cell bitmap font (a thin wrapper over
 * `pixfont.CellFont`, which owns the glyph table). `first`..`last` is the
 * code range `has` accepts; it is a range test, not glyph-set membership
 * (`0x7F..0x9F` are "had" and draw blank), kept so the pixel gate measures
 * the port — the glyph-set `has` is the follow-up. One font for both shells:
 * [[CellFont.Spleen16x32]] is Latin-1 (32..255); the compositor's ASCII
 * header and `Spleen16x32Latin1` are gone.
 */
final case class CellFont(font: pixfont.CellFont, first: Int, last: Int):
  /** Cell width in pixels. */
  def w: Int = font.metrics.cellW
  /** Cell height in pixels. */
  def h: Int = font.metrics.cellH
  def columns(px: Int): Int = math.max(0, px / w)
  def rows(px: Int): Int    = math.max(0, px / h)
  def textSize(s: String): Size = Size(s.length * w, h)
  def has(c: Char): Boolean = c >= first && c <= last

object CellFont:
  val Spleen16x32: CellFont = CellFont(pixfont.CellFont.Spleen16x32, 32, 255)
  /** The half-size Spleen, the same Latin-1 range (the agentica window's `font: "8x16"`). */
  val Spleen8x16: CellFont = CellFont(pixfont.CellFont.Spleen8x16, 32, 255)
