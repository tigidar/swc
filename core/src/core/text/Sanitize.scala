package core.text

/**
 * The control-character filter untrusted text goes through before
 * it reaches a widget (agentica-window design §5) — paste is a second
 * untrusted input path (an fd from another client), same rule as the agent's
 * own output. Drops `< 0x20` except `\n`, `0x7F`, and `0x80-0x9F`; nothing
 * above Latin-1 is touched here (the cell font's own `?` fallback handles
 * that, `Raster.scala:30-37`). [[isControl]] is the one definition
 * of that dropped set in `core`; every other caller takes it from here.
 */
object Sanitize:

  /** C0 (below 0x20), DEL (0x7F) and C1 (0x80..0x9F): the set every sanitiser in `core` drops. */
  def isControl(cp: Int): Boolean = cp < 0x20 || cp == 0x7F || (cp >= 0x80 && cp <= 0x9F)

  def text(s: String): String =
    s.filter(c => c == '\n' || !isControl(c.toInt))
