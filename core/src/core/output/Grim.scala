package core.output

import core.input.HelpText

/**
 * The `grim` command line for `Super+P`: the whole output, no
 * region. The file lands in `~/Pictures/Screenshots` as
 * `<yyyymmdd-HHMMSS>-<output>.png`. The output name is POSIX single-quoted,
 * so any name is one literal word in the `sh -c` script.
 */
object Grim:

  def screenshot(output: OutputId): List[String] =
    val name = HelpText.shellQuote(OutputId.value(output))
    val dir  = "\"$HOME/Pictures/Screenshots\""
    List("sh", "-c",
      s"""mkdir -p $dir && grim -o $name "$$HOME/Pictures/Screenshots/$$(date +%Y%m%d-%H%M%S)-"$name".png"""")
