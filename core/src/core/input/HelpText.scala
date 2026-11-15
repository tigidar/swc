package core.input

/**
 * The `Super+S` overlay text, built from [[KeyBindingMap.help]].
 *
 * `lines` is the text; `render` is the `sh -c` script that prints it in a
 * terminal and waits for a key. Every line is passed to `printf '%s\n'` as a
 * single-quoted word, so `'`, `$`, `\` and backticks print verbatim.
 */
object HelpText:

  /** Not bindings: `wf-recorder` commands shown under the table. */
  private val footer = Vector(
    "RECORDING",
    "  wf-recorder -f out.mp4",
    "  wf-recorder --audio -f out.mp4",
    "",
    "Press any key to close...",
  )

  def lines(entries: Seq[HelpEntry]): Vector[String] =
    val width  = entries.map(_.chord.length).maxOption.getOrElse(0)
    val groups = entries.map(_.group).distinct
    val body = groups.toVector.flatMap { g =>
      g +: entries.filter(_.group == g).toVector.map(e => s"  ${e.chord.padTo(width, ' ')}  ${e.text}") :+ ""
    }
    Vector("SWC Keybindings", "===============", "") ++ body ++ footer

  /** POSIX single-quote `s` as one shell word. */
  def shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

  def render(entries: Seq[HelpEntry]): String =
    "printf '%s\\n' " + lines(entries).map(shellQuote).mkString(" ") + "; read -n 1"
