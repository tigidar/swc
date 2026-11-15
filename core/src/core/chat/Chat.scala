package core.chat

/** Who a transcript line is from; the overlay colours each role. */
enum ChatRole:
  case User, Agent, Tool, Error

case class ChatLine(role: ChatRole, text: String)

/**
 * The agent chat overlay. `transcript` is session-only and capped
 * by [[TranscriptCap]]; `scroll` counts wrapped rows up from the bottom;
 * `pending` is the query in flight (one at a time); `nextId` the next query id.
 * The [[TranscriptView]] adapter numbers the lines with `dropped`, the
 * lines the cap took: the overlay selects nothing and keeps no query per line,
 * so its id is the session's line number, stable across appends and the cap.
 */
case class ChatState(
  open:       Boolean          = false,
  input:      String           = "",
  transcript: Vector[ChatLine] = Vector.empty,
  scroll:     Int              = 0,
  pending:    Option[Long]     = None,
  nextId:     Long             = 0L,
  dropped:    Long             = 0L
) extends TranscriptView:
  /** Append `line` under [[TranscriptCap]]. */
  def append(line: ChatLine): ChatState =
    val kept = TranscriptCap(transcript :+ line)(_.text)
    copy(transcript = kept, dropped = dropped + transcript.length + 1 - kept.length)

  def lines: Vector[TranscriptLine] =
    transcript.zipWithIndex.map { (l, i) =>
      val id = LineId.fromLong(dropped + i)
      TranscriptLine(id, id.queryId, l.role, l.text)
    }

object ChatState:
  val MaxLines = TranscriptCap.MaxLines
  /** The chars after which a streamed agent line ends: the next delta starts a new line, so [[TranscriptCap]] runs. */
  val MaxStreamLine = 65536
  val empty: ChatState = ChatState()
