package core.sys.mem

/** One `/proc/swaps` row. `sizeKb`/`usedKb` are already kB, like `/proc/meminfo`. */
final case class SwapDev(path: String, kind: String, sizeKb: Long, usedKb: Long, priority: Int)

/**
 * `/proc/swaps` parser. Pure and total:
 * the header line is skipped, a row this kernel's format does not match
 * is dropped, never thrown on (R1). A header-only file (no swap devices, as on
 * the laptop) parses to `Nil`.
 */
object Swaps:

  def parse(text: String): List[SwapDev] =
    text.linesIterator.toList match
      case Nil          => Nil
      case _ :: rows    => rows.flatMap(parseRow)

  private def parseRow(line: String): Option[SwapDev] =
    if line.isBlank then None
    else
      line.trim.split("\\s+").toList match
        case path :: kind :: size :: used :: priority :: Nil =>
          for
            s <- size.toLongOption
            u <- used.toLongOption
            p <- priority.toIntOption
          yield SwapDev(unescape(path), kind, s, u, p)
        case _ => None

  /** `/proc/swaps` octal-escapes ` \t\n\\` as `\040 \011 \012 \134` (same convention as `/proc/self/mountinfo`). */
  private def unescape(path: String): String =
    path
      .replace("\\040", " ")
      .replace("\\011", "\t")
      .replace("\\012", "\n")
      .replace("\\134", "\\")
