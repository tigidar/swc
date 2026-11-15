package core.sys.dev

/** One `/proc/asound/cards` record. */
final case class Card(index: Int, id: String, driver: String, longName: String)

enum PcmState:
  case Closed, Running, Unknown
  case Open(state: String)

/**
 * One playback substream's state, `path` its place under `/proc/asound`
 * (`card0/pcm3p/sub0`).
 */
final case class PcmSub(path: String, state: PcmState)

/** Pure parsers for `/proc/asound/cards` and each playback substream's `status`. */
object Asound:

  // ` 0 [sofhdadsp      ]: sof-hda-dsp - sof-hda-dsp`, then the long name
  // on the next, indented line.
  private val Head = """\s*(\d+)\s+\[([^\]]*)\]:\s*(\S+)\s+-\s*(.*)""".r

  /** A head line without its long-name line keeps an empty `longName`. Total. */
  def cards(text: String): List[Card] =
    def go(lines: List[String]): List[Card] = lines match
      case Head(i, id, drv, _) :: rest =>
        val (long, tail) = rest match
          case next :: more if !Head.matches(next) => (next.trim, more)
          case _                                   => ("", rest)
        i.toIntOption.map(Card(_, id.trim, drv, long)).toList ++ go(tail)
      case _ :: rest => go(rest)
      case Nil       => Nil
    go(text.linesIterator.toList)

  /** `closed` → Closed, `state: RUNNING` → Running, other `state:` words → Open, else Unknown. */
  def pcmState(statusText: String): PcmState =
    val lines = statusText.linesIterator.map(_.trim).filter(_.nonEmpty).toList
    if lines.headOption.contains("closed") then PcmState.Closed
    else
      lines.collectFirst {
        case l if l.startsWith("state:") => l.stripPrefix("state:").trim
      } match
        case Some("RUNNING")           => PcmState.Running
        case Some(w) if w.nonEmpty     => PcmState.Open(w)
        case _                         => PcmState.Unknown
