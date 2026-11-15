package core.widget

import java.nio.charset.StandardCharsets

/**
 * A multi-line text editor — buffer plus cursor (`0..buffer.length`)
 * over `\n`-separated lines (agentica-window design §4 "Input editor"). Editing
 * acts at the cursor; `Home`/`End` go to the start/end of the cursor's line.
 * The buffer never grows past [[TextArea.MaxBytes]] of UTF-8: an insert that
 * would cross it is dropped and the area is unchanged. Control characters
 * other than the [[newLine]] are dropped too. Display wraps with
 * [[TextLayout.wrap]].
 */
final case class TextArea private (buffer: String, cursor: Int, bytes: Int):

  def text: String = buffer
  def length: Int  = buffer.length
  def isEmpty: Boolean = buffer.isEmpty

  /** Insert `ch` at the cursor; controls (other than `\n`, see [[newLine]]) and over-cap input are dropped. */
  def insert(ch: Char): TextArea =
    if ch < ' ' || ch == '\u007f' then this else put(ch)

  /** Shift+Return: a line break at the cursor (within the cap). */
  def newLine: TextArea = put('\n')

  private def put(ch: Char): TextArea =
    val add = TextArea.utf8Bytes(ch.toString)
    if bytes + add > TextArea.MaxBytes then this
    else TextArea(buffer.take(cursor) + ch + buffer.drop(cursor), cursor + 1, bytes + add)

  /**
   * Clipboard paste at the cursor — untrusted text from another
   * client's fd. Sanitised first ([[core.text.Sanitize.text]], drops the
   * same control codes [[insert]] drops plus `0x7F`/`0x80-0x9F`), then cut
   * to whatever is left of the cap: the first `MaxBytes - bytes` UTF-8 bytes
   * of the sanitised text, by code point — a surrogate pair split at the
   * cut would otherwise measure wrong (each half alone is an invalid,
   * 3-byte-replacement UTF-8 sequence; joined, the pair is 4 bytes) and let
   * the buffer past the cap.
   */
  def paste(text: String): TextArea =
    val sanitized = core.text.Sanitize.text(text)
    val available = TextArea.MaxBytes - bytes
    if available <= 0 then this
    else
      val kept = new StringBuilder
      var added = 0
      var i = 0
      var stop = false
      while i < sanitized.length && !stop do
        val cp = sanitized.codePointAt(i)
        val add = TextArea.utf8Bytes(new String(Character.toChars(cp)))
        if added + add > available then stop = true
        else
          kept ++= new String(Character.toChars(cp))
          added += add
          i += Character.charCount(cp)
      val toInsert = kept.result()
      if toInsert.isEmpty then this
      else TextArea(buffer.take(cursor) + toInsert + buffer.drop(cursor), cursor + toInsert.length, bytes + added)

  def backspace: TextArea =
    if cursor == 0 then this
    else
      val removed = buffer.substring(cursor - 1, cursor)
      TextArea(buffer.take(cursor - 1) + buffer.drop(cursor), cursor - 1, bytes - TextArea.utf8Bytes(removed))

  /** Forward delete — the code unit after the cursor; a no-op at the end. */
  def delete: TextArea =
    if cursor == buffer.length then this
    else
      val removed = buffer.substring(cursor, cursor + 1)
      TextArea(buffer.take(cursor) + buffer.drop(cursor + 1), cursor, bytes - TextArea.utf8Bytes(removed))

  def left: TextArea  = copy(cursor = math.max(0, cursor - 1))
  def right: TextArea = copy(cursor = math.min(buffer.length, cursor + 1))

  /**
   * The cursor to the same display column ([[TextArea.cursorRowCol]]) on the row
   * above/below the one it wraps to at `columns`, clamped to that row's length; a no-op on the
   * first row (`up`) or the last (`down`).
   */
  def up(columns: Int): TextArea   = moveRow(columns, -1)
  def down(columns: Int): TextArea = moveRow(columns, 1)

  private def moveRow(columns: Int, delta: Int): TextArea =
    val width = math.max(1, columns)
    val (row, col) = TextArea.cursorRowCol(buffer, cursor, width)
    val rows = TextArea.computeRows(buffer, width)
    val target = row + delta
    if target < 0 || target >= rows.length then this
    else
      val (start, len) = rows(target)
      copy(cursor = start + math.min(col, len))

  /** The start of the cursor's line (just after the previous `\n`). */
  def home: TextArea = copy(cursor = buffer.lastIndexOf('\n', cursor - 1) + 1)

  /** The end of the cursor's line (at the next `\n`, else the buffer's end). */
  def end: TextArea =
    val n = buffer.indexOf('\n', cursor)
    copy(cursor = if n < 0 then buffer.length else n)

  /** Editing inputs act at the cursor; Submit/Cancel/Up/Down belong to the owner and leave the area unchanged. */
  def handle(input: WidgetInput): TextArea = input match
    case WidgetInput.Character(ch) => insert(ch)
    case WidgetInput.Backspace     => backspace
    case WidgetInput.Delete        => delete
    case WidgetInput.Left          => left
    case WidgetInput.Right         => right
    case WidgetInput.Home          => home
    case WidgetInput.End           => end
    case WidgetInput.Submit | WidgetInput.Cancel | WidgetInput.Up | WidgetInput.Down => this

  /** The buffer wrapped at `columns` for display: no row is wider than `max(1, columns)`. */
  def wrap(columns: Int): Vector[String] = TextLayout.wrap(buffer, columns)

object TextArea:

  /** The cap: 64 KiB of UTF-8. */
  val MaxBytes: Int = 64 * 1024

  val empty: TextArea = TextArea("", 0, 0)

  /**
   * The (row, col) of absolute offset `at` in `text` after
   * [[TextLayout.wrap]] at `columns` — a display-position helper for a
   * caller that draws a caret at a cursor offset over text that may carry
   * a prefix [[TextLayout.wrap]] does not know about (`ChatWindow`'s
   * `Prompt`). Mirrors [[TextLayout.wrap]]'s own cut rule row by row
   * instead of post-processing its `Vector[String]`, because two wrapped
   * rows of one long line and two short lines that happen to wrap the same
   * are indistinguishable from the text alone. At a wrap boundary, a row
   * ending on a dropped space keeps the offset right after its last shown
   * character; a hard cut (no space to drop) hands it to the next row's
   * start instead, so the column this returns never reaches `columns`
   * except when `at` is the end of the whole (possibly multi-line) text and
   * its last row is exactly `columns` wide — guarded by capping the column
   * at `columns - 1`, so a caller's one-cell caret draw always stays on the
   * grid (`ChatWindow.draws`'s "every draw stays inside" invariant).
   */
  def cursorRowCol(text: String, at: Int, columns: Int): (Int, Int) =
    val width = math.max(1, columns)
    val rows = computeRows(text, width)
    var bestRow = 0
    for i <- rows.indices do if rows(i)._1 <= at then bestRow = i
    (bestRow, math.min(at - rows(bestRow)._1, width - 1))

  /**
   * The inverse of [[cursorRowCol]] — the offset of display column `col` on wrapped
   * row `row` of `text` at `columns` (`row` clamped into the wrapped line count, `col` into the
   * row's own length). `offsetAt(text, cursorRowCol(text, o, columns), columns) == o` for every
   * offset `o` that is not a dropped wrap space ([[cursorRowCol]]'s doc) — such an `o` sits one
   * past its row's own length, capped below `columns`'s own cap there.
   */
  def offsetAt(text: String, row: Int, col: Int, columns: Int): Int =
    val width = math.max(1, columns)
    val rows = computeRows(text, width)
    val (start, len) = rows(math.max(0, math.min(row, rows.length - 1)))
    start + math.max(0, math.min(col, len))

  /**
   * The rows [[cursorRowCol]] and [[offsetAt]] both wrap `text` into at `width`: each row's
   * start offset and its own shown length (short of `width` at a dropped wrap space or a hard
   * newline; the dropped space itself is not part of either row).
   */
  private def computeRows(text: String, width: Int): Vector[(Int, Int)] =
    val rows = Vector.newBuilder[(Int, Int)]
    var lineStart = 0
    for seg <- text.split("\n", -1) do
      if seg.isEmpty then rows += ((lineStart, 0))
      else
        var rest = seg
        var pos = lineStart
        while rest.length > width do
          val cut = rest.lastIndexOf(' ', width)
          val consumed = if cut > 0 then cut + 1 else width
          rows += ((pos, if cut > 0 then cut else width))
          pos += consumed
          rest = rest.drop(consumed)
        rows += ((pos, rest.length))
      lineStart += seg.length + 1
    rows.result()

  /** `text` (controls other than `\n` dropped, cut at the cap) with the cursor at its end. */
  def of(text: String): TextArea =
    val kept = new StringBuilder
    var bytes = 0
    text.iterator.filter(c => c == '\n' || (c >= ' ' && c != '\u007f')).foreach { c =>
      val add = utf8Bytes(c.toString)
      if bytes + add <= MaxBytes then
        kept += c
        bytes += add
    }
    TextArea(kept.result(), kept.length, bytes)

  private def utf8Bytes(s: String): Int = s.getBytes(StandardCharsets.UTF_8).length
