package core.chat

import core.widget.TextLayout

/**
 * A transcript line's identity (agentica-window design §6),
 * `(queryId << 16) | ordinal`, stable within a session. The ordinal wraps at
 * 2^16: the survivors of one query are consecutive and at most
 * [[TranscriptCap.MaxLines]], so two live lines never share an id.
 */
opaque type LineId = Long

object LineId:
  private inline val OrdinalBits = 16
  private inline val OrdinalMask = 0xFFFFL

  def apply(queryId: Long, ordinal: Int): LineId = (queryId << OrdinalBits) | (ordinal & OrdinalMask)
  def fromLong(value: Long): LineId = value

  given Ordering[LineId] = Ordering.Long

  extension (id: LineId)
    def value: Long = id
    def queryId: Long = id >>> OrdinalBits
    def ordinal: Int = (id & OrdinalMask).toInt

final case class TranscriptLine(id: LineId, queryId: Long, role: ChatRole, text: String)

/** All the window and the overlay need of a conversation; a graph projection implements it later. */
trait TranscriptView:
  /** Oldest first, already capped. */
  def lines: Vector[TranscriptLine]
  def pending: Option[Long]

/** What `promote` makes of a bookmark (conversation-graph round 2, Q5); `wire` is its `as`. */
enum PromoteAs(val wire: String):
  case Fragment extends PromoteAs("fragment")
  case Skill    extends PromoteAs("skill")

/**
 * What the window emits besides `AgentRequest`. `ChatWindow.dispatch` turns an
 * intent into wire lines when the link's `hello` allows it. `Select` is local
 * until a later ticket wires it (`select` is the graph's node selection).
 */
enum UiIntent:
  case Select(id: LineId)
  case Bookmark(ids: Set[LineId])
  case Promote(ids: Set[LineId], as: PromoteAs)

/** The transcript caps of design §5 "Flood": oldest lines dropped until both hold; the newest always stays. */
object TranscriptCap:
  val MaxLines = 2000
  val MaxBytes = 1 << 20

  private def utf8Bytes(s: String): Int = s.getBytes("UTF-8").length

  def apply[A](lines: Vector[A])(text: A => String): Vector[A] =
    val kept = lines.takeRight(MaxLines)
    var total = kept.foldLeft(0L)((n, l) => n + utf8Bytes(text(l)))
    var from = 0
    while total > MaxBytes && from < kept.length - 1 do
      total -= utf8Bytes(text(kept(from)))
      from += 1
    kept.drop(from)

/** The window's transcript: capped lines, and the query and ordinal the next line of that query takes. */
final case class Transcript(
  lines:   Vector[TranscriptLine] = Vector.empty,
  query:   Long                   = 0L,
  ordinal: Int                    = 0
):
  def append(queryId: Long, role: ChatRole, text: String): Transcript =
    val ord = if queryId == query then ordinal else 0
    Transcript(TranscriptCap(lines :+ TranscriptLine(LineId(queryId, ord), queryId, role, text))(_.text), queryId, ord + 1)

  /** Streamed text continues the last line: its id stays. */
  def extendLast(text: String): Transcript =
    lines.lastOption.fold(this)(l => copy(lines = TranscriptCap(lines.init :+ l.copy(text = l.text + text))(_.text)))

  def keepLast(n: Int): Transcript = copy(lines = lines.takeRight(n))

  def chatLines: Vector[ChatLine] = lines.map(l => ChatLine(l.role, l.text))

object Transcript:
  val empty: Transcript = Transcript()

  /** `lines` as query 0's first ordinals. */
  def of(lines: Vector[ChatLine]): Transcript =
    lines.foldLeft(empty)((t, l) => t.append(0L, l.role, l.text))

/** The one transcript renderer of the overlay and the window. Rows are sanitised and wrapped; a row keeps its line's id. */
object TranscriptRender:

  final case class Row(id: LineId, role: ChatRole, text: String, selected: Boolean)

  private def all(v: TranscriptView, columns: Int, selected: Set[LineId]): Vector[Row] =
    v.lines.flatMap(l =>
      TextLayout.wrap(ChatLayout.sanitize(l.text), columns).map(Row(l.id, l.role, _, selected.contains(l.id))))

  /** The `rows` rows ending `scroll` rows above the bottom (clamped to the content), fewer when there are fewer. */
  def rows(v: TranscriptView, columns: Int, rows: Int, scroll: Int, selected: Set[LineId]): Vector[Row] =
    TextLayout.scroll(all(v, columns, selected), rows, scroll)

  /** The scroll nearest to `scroll` that shows line `id`'s first row; `scroll` when the line is not there. */
  def scrollTo(v: TranscriptView, columns: Int, rows: Int, scroll: Int, id: LineId): Int =
    val wrapped = all(v, columns, Set.empty)
    val first = wrapped.indexWhere(_.id == id)
    if first < 0 then scroll
    else
      val last = wrapped.lastIndexWhere(_.id == id)
      val n = wrapped.length
      val r = math.max(0, rows)
      val end = n - math.min(math.max(0, scroll), TextLayout.maxScroll(n, r))
      val moved =
        if first < end - r then first + r
        else if last >= end then math.min(last + 1, first + r)
        else end
      n - moved
