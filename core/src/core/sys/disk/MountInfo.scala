package core.sys.disk

/**
 * One `/proc/self/mountinfo` row (`proc.rst` §3.5).
 * Field 7 (optional fields, zero or more `tag[:value]` tokens before the
 * `-` separator) and the super options (after the source) are not kept —
 * nothing downstream needs them.
 */
final case class Mount(
  id: Int,
  majMin: (Int, Int),
  root: String,
  point: String,
  options: List[String],
  fsType: String,
  source: String
)

/**
 * Pure parser for `/proc/self/mountinfo`. A line not
 * shaped like the format (no ` - ` separator, too few fields on either
 * side, a non-numeric id or `major:minor`) is dropped, never thrown on
 * (R1).
 */
object MountInfo:

  def parse(text: String): List[Mount] =
    text.linesIterator.flatMap(parseLine).toList

  private def parseLine(line: String): Option[Mount] =
    if line.isBlank then None
    else
      line.trim.split(" - ", 2).toList match
        case before :: after :: Nil =>
          val beforeFields = before.split(' ').toList
          val afterFields  = after.split(' ').toList
          if beforeFields.length < 6 || afterFields.length < 2 then None
          else
            for
              id     <- beforeFields(0).toIntOption
              majMin <- parseMajMin(beforeFields(2))
            yield Mount(
              id      = id,
              majMin  = majMin,
              root    = unescape(beforeFields(3)),
              point   = unescape(beforeFields(4)),
              options = beforeFields(5).split(',').toList,
              fsType  = afterFields(0),
              source  = unescape(afterFields(1))
            )
        case _ => None

  private def parseMajMin(s: String): Option[(Int, Int)] =
    s.split(':').toList match
      case maj :: min :: Nil => for M <- maj.toIntOption; m <- min.toIntOption yield (M, m)
      case _                 => None

  /** `mountinfo` octal-escapes ` \t\n\\` as `\040 \011 \012 \134` (same convention as [[core.sys.mem.Swaps]]'s `/proc/swaps`). */
  private def unescape(s: String): String =
    s.replace("\\040", " ").replace("\\011", "\t").replace("\\012", "\n").replace("\\134", "\\")
