package core.ipc

import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import core.agent.SessionId

/**
 * The agent pipe protocol, frozen for the follow-up.
 * NDJSON, one object per line, discriminator `type`.
 *
 * Compositor → agent:
 *   {"type":"query","id":1,"text":"…"}
 *   {"type":"cancel","id":1}
 *
 * Agent → compositor (`text` may repeat; `done` or `error` ends the id):
 *   {"type":"text","id":1,"text":"…"}
 *   {"type":"tool","id":1,"universe":"…","code":"…"}
 *   {"type":"result","id":1,"text":"…"}
 *   {"type":"done","id":1,"usage":{"prompt":12,"completion":34}}
 *   {"type":"error","id":1,"message":"…"}
 *
 * The window's handshake-gated half (conversation-graph §5): the
 * window opens with {"type":"hello","v":2}; an agent that answers
 * {"type":"hello","v":2,"features":["bookmark",…]} also takes
 *   {"type":"bookmark","name":"…","roots":[1,2]}
 *   {"type":"promote","id":1,"bookmark":"…","as":"fragment"|"skill"}
 *   {"type":"unmark","name":"…"}
 * `hello` is no [[ChatEvent]]: it has no query id, and the overlay never sees it.
 * The window's `hello` asks `"features":["graph-delta"]`; a harness whose
 * answer lists it sends the first `graph` of a session whole with `"seq":n` and every later one as
 *   {"type":"graph","delta":true,"base":n,"seq":n+1,"nodes":[changed…],"bookmarks":[…],"conversations":[…],"conv":…,"session":…}
 *
 * The harness's sessions: the window also sends
 *   {"type":"open","id":1,"connector":"…","title":"…"}   → {"type":"opened","id":1,"session":"s-…"}
 *   {"type":"attach","id":1,"session":"s-…"}             → `done` for the id, or `error`
 * and every other line, both ways, may end in "session":"s-…". Absent is the
 * connection's default session, so a line without one has the bytes it had before.
 *
 * The harness's connectors and its graph snapshot:
 *   {"type":"connectors","id":1}                  → {"type":"connectors","id":1,"items":[{"id":…,"mode":…,"fp":…|null,"available":…,"usage":{…}},…]}
 *   {"type":"connect","id":1,"connector":"…"}     → `done` for the id, or `error`
 * `error` may carry a `code` ("login-needed"). `open` may name a stored `conv`.
 * The harness's `graph` line ([[GraphSnapshot]], conversation-graph §5) is no
 * [[ChatEvent]] and the overlay never sees it; a `connectors` line is one, and it ignores it.
 *
 * The harness's sessions list:
 *   {"type":"sessions","id":1}                    → {"type":"sessions","id":1,"items":[{"id":…,"connector":…,"title":…,"state":"idle|busy|closed","usage":{…}},…]}
 * a `sessions` line is a [[ChatEvent]] the overlay ignores, like `connectors`.
 */
enum AgentRequest:
  case Query(id: Long, text: String, session: Option[SessionId] = None)
  case Cancel(id: Long, session: Option[SessionId] = None)
  case Hello(v: Int, features: List[String] = Nil)
  case Bookmark(name: String, roots: List[Long], session: Option[SessionId] = None)
  case Promote(id: Long, bookmark: String, as: String, session: Option[SessionId] = None)
  /** The harness drops the bookmark; its next `graph` no longer lists it. */
  case Unmark(name: String, session: Option[SessionId] = None)
  case Open(id: Long, connector: Option[String] = None, title: Option[String] = None, conv: Option[String] = None)
  case Attach(id: Long, session: SessionId)
  case Connectors(id: Long)
  case Connect(id: Long, connector: String, session: Option[SessionId] = None)
  case Sessions(id: Long)

/** The agent's answer to [[AgentRequest.Hello]]. */
final case class HelloReply(v: Int, features: List[String])

/** The harness's answer to [[AgentRequest.Open]]. */
final case class OpenedReply(id: Long, session: SessionId)

/** A `connectors` item's token counts; `remaining` only when the provider reports it. */
final case class ConnectorUsage(prompt: Long = 0L, completion: Long = 0L, remaining: Option[Long] = None)

/** One `connectors` item: the five fields the wire has, all public metadata (custody design §5). */
final case class ConnectorItem(id: String, mode: String, fp: Option[String], available: Boolean, usage: ConnectorUsage = ConnectorUsage())

/** One `sessions` item: the five fields the wire has, all public metadata (custody design §5). */
final case class SessionItem(id: String, connector: String, title: String, state: String, usage: ConnectorUsage = ConnectorUsage())

/** One node of a `graph` line, as far as the transcript pane reads it. */
final case class GraphNode(id: Long, role: String, pruned: Boolean = false, lines: List[String] = Nil)

/** One entry of a `graph` line's `conversations`. */
final case class GraphConversation(id: String, title: String)

/** One entry of a `graph` line's `bookmarks`: its name and its roots (node ids); `hash` and `created` are not read. */
final case class GraphBookmark(name: String, roots: List[Long] = Nil)

/**
 * What the window reads of the harness's `graph` line. `bookmarks` too.
 * `conv`, the id of the conversation the nodes come from, the string a
 * `conversations` entry of another session's `graph` lists it under; `None` from an older harness.
 * `delta`: `nodes` are only those added or changed since the snapshot `base`;
 * `seq` this snapshot's number in its session. A line without them is a whole snapshot.
 */
final case class GraphSnapshot(nodes: List[GraphNode], conversations: List[GraphConversation], session: Option[SessionId],
    bookmarks: List[GraphBookmark] = Nil, conv: Option[String] = None, delta: Boolean = false, base: Option[Long] = None,
    seq: Option[Long] = None)

/** What the agent (or the shell's echo backend) sends back for a query id. */
enum ChatEvent:
  case Text(id: Long, text: String, session: Option[SessionId] = None)
  case Tool(id: Long, universe: String, code: String, session: Option[SessionId] = None)
  case Result(id: Long, text: String, session: Option[SessionId] = None)
  case Done(id: Long, prompt: Long, completion: Long, session: Option[SessionId] = None)
  case Error(id: Long, message: String, session: Option[SessionId] = None, code: Option[String] = None)
  case Connectors(id: Long, items: List[ConnectorItem], session: Option[SessionId] = None)
  case Sessions(id: Long, items: List[SessionItem], session: Option[SessionId] = None)

  def id: Long
  def session: Option[SessionId]

/** Line codec for [[AgentRequest]] / [[ChatEvent]] (jsoniter-scala). */
object AgentCodec:

  val HelloVersion = 2
  /** The feature the window's `hello` asks for (the harness's `ServeV2.GraphDelta`). */
  val GraphDelta = "graph-delta"

  // Wire shapes: `ChatEvent.Done` nests its token counts under `usage`.
  private sealed trait EventWire
  private case class TextW(id: Long, text: String, session: Option[SessionId] = None)                   extends EventWire
  private case class ToolW(id: Long, universe: String, code: String, session: Option[SessionId] = None) extends EventWire
  private case class ResultW(id: Long, text: String, session: Option[SessionId] = None)                 extends EventWire
  private case class Usage(prompt: Long, completion: Long)
  private case class DoneW(id: Long, usage: Usage, session: Option[SessionId] = None)                   extends EventWire
  private case class ErrorW(id: Long, message: String, session: Option[SessionId] = None, code: Option[String] = None) extends EventWire
  private case class ConnectorsW(id: Long, items: List[ConnectorItem], session: Option[SessionId] = None) extends EventWire
  private case class SessionsW(id: Long, items: List[SessionItem], session: Option[SessionId] = None) extends EventWire

  private given JsonValueCodec[AgentRequest] = JsonCodecMaker.make(
    CodecMakerConfig
      .withDiscriminatorFieldName(Some("type"))
      .withAdtLeafClassNameMapper {
        case "core.ipc.AgentRequest$.Query"  => "query"
        case "core.ipc.AgentRequest$.Cancel" => "cancel"
        case "core.ipc.AgentRequest$.Hello"    => "hello"
        case "core.ipc.AgentRequest$.Bookmark" => "bookmark"
        case "core.ipc.AgentRequest$.Promote"  => "promote"
        case "core.ipc.AgentRequest$.Unmark"   => "unmark"
        case "core.ipc.AgentRequest$.Open"     => "open"
        case "core.ipc.AgentRequest$.Attach"   => "attach"
        case "core.ipc.AgentRequest$.Connectors" => "connectors"
        case "core.ipc.AgentRequest$.Connect"    => "connect"
        case "core.ipc.AgentRequest$.Sessions"   => "sessions"
      }
  )

  private given JsonValueCodec[EventWire] = JsonCodecMaker.make(
    CodecMakerConfig
      .withDiscriminatorFieldName(Some("type"))
      .withTransientEmpty(false)
      .withAdtLeafClassNameMapper {
        case "core.ipc.AgentCodec$.TextW"   => "text"
        case "core.ipc.AgentCodec$.ToolW"   => "tool"
        case "core.ipc.AgentCodec$.ResultW" => "result"
        case "core.ipc.AgentCodec$.DoneW"   => "done"
        case "core.ipc.AgentCodec$.ErrorW"  => "error"
        case "core.ipc.AgentCodec$.ConnectorsW" => "connectors"
        case "core.ipc.AgentCodec$.SessionsW"   => "sessions"
      }
  )

  private case class HelloW(`type`: String, v: Int, features: List[String] = Nil)
  private given JsonValueCodec[HelloW] = JsonCodecMaker.make(CodecMakerConfig.withTransientEmpty(false))

  private case class OpenedW(`type`: String, id: Long, session: SessionId)
  private given JsonValueCodec[OpenedW] = JsonCodecMaker.make

  /**
   * A `graph` line's `bookmarks`, read leniently: an absent, `null` or malformed field
   * (any entry without a `name`, a root that is no number) is the empty list, never a failed line,
   * since the nodes and conversations of the same line still count.
   */
  private final case class BookmarksW(items: List[GraphBookmark])
  private val strictBookmarks: JsonValueCodec[List[GraphBookmark]] = JsonCodecMaker.make(CodecMakerConfig.withTransientEmpty(false))
  private given JsonValueCodec[BookmarksW] = new JsonValueCodec[BookmarksW]:
    def nullValue: BookmarksW = BookmarksW(Nil)
    def decodeValue(in: JsonReader, default: BookmarksW): BookmarksW =
      in.setMark()
      try
        val items = strictBookmarks.decodeValue(in, Nil)
        in.resetMark()
        BookmarksW(items)
      catch case _: JsonReaderException =>
        in.rollbackToMark()
        in.skip()
        BookmarksW(Nil)
    def encodeValue(x: BookmarksW, out: JsonWriter): Unit = strictBookmarks.encodeValue(x.items, out)

  private case class GraphW(`type`: String, nodes: List[GraphNode] = Nil, conversations: List[GraphConversation] = Nil,
    session: Option[SessionId] = None, bookmarks: BookmarksW = BookmarksW(Nil), conv: Option[String] = None,
    delta: Boolean = false, base: Option[Long] = None, seq: Option[Long] = None)
  private given JsonValueCodec[GraphW] = JsonCodecMaker.make(CodecMakerConfig.withTransientEmpty(false))

  private def toWire(e: ChatEvent): EventWire = e match
    case ChatEvent.Text(id, text, s)           => TextW(id, text, s)
    case ChatEvent.Tool(id, universe, code, s) => ToolW(id, universe, code, s)
    case ChatEvent.Result(id, text, s)         => ResultW(id, text, s)
    case ChatEvent.Done(id, p, c, s)           => DoneW(id, Usage(p, c), s)
    case ChatEvent.Error(id, message, s, c)    => ErrorW(id, message, s, c)
    case ChatEvent.Connectors(id, items, s)    => ConnectorsW(id, items, s)
    case ChatEvent.Sessions(id, items, s)      => SessionsW(id, items, s)

  private def fromWire(w: EventWire): ChatEvent = w match
    case TextW(id, text, s)           => ChatEvent.Text(id, text, s)
    case ToolW(id, universe, code, s) => ChatEvent.Tool(id, universe, code, s)
    case ResultW(id, text, s)         => ChatEvent.Result(id, text, s)
    case DoneW(id, Usage(p, c), s)    => ChatEvent.Done(id, p, c, s)
    case ErrorW(id, message, s, c)    => ChatEvent.Error(id, message, s, c)
    case ConnectorsW(id, items, s)    => ChatEvent.Connectors(id, items, s)
    case SessionsW(id, items, s)      => ChatEvent.Sessions(id, items, s)

  def encodeRequest(r: AgentRequest): String = writeToString(r)

  def parseRequest(line: String): Either[String, AgentRequest] =
    try Right(readFromString[AgentRequest](line.trim))
    catch case e: JsonReaderException => Left(e.getMessage)

  def encodeEvent(e: ChatEvent): String = writeToString(toWire(e))

  def parseEvent(line: String): Either[String, ChatEvent] =
    try Right(fromWire(readFromString[EventWire](line.trim)))
    catch case e: JsonReaderException => Left(e.getMessage)

  def encodeHello(h: HelloReply): String = writeToString(HelloW("hello", h.v, h.features))

  /** A `hello` line; a Left for anything else, a line of another `type` included. */
  def parseHello(line: String): Either[String, HelloReply] =
    try
      val w = readFromString[HelloW](line.trim)
      if w.`type` == "hello" then Right(HelloReply(w.v, w.features)) else Left(s"not hello: ${w.`type`}")
    catch case e: JsonReaderException => Left(e.getMessage)

  def encodeOpened(o: OpenedReply): String = writeToString(OpenedW("opened", o.id, o.session))

  /** An `opened` line; a Left for anything else, a line of another `type` included. */
  def parseOpened(line: String): Either[String, OpenedReply] =
    try
      val w = readFromString[OpenedW](line.trim)
      if w.`type` == "opened" then Right(OpenedReply(w.id, w.session)) else Left(s"not opened: ${w.`type`}")
    catch case e: JsonReaderException => Left(e.getMessage)

  def encodeGraph(g: GraphSnapshot): String = writeToString(GraphW("graph", g.nodes, g.conversations, g.session, BookmarksW(g.bookmarks), g.conv,
    g.delta, g.base, g.seq))

  /** A `graph` line; a Left for anything else, a line of another `type` included. Fields the window does not read are skipped. */
  def parseGraph(line: String): Either[String, GraphSnapshot] =
    try
      val w = readFromString[GraphW](line.trim)
      if w.`type` == "graph" then Right(GraphSnapshot(w.nodes, w.conversations, w.session, w.bookmarks.items, w.conv, w.delta, w.base, w.seq))
      else Left(s"not graph: ${w.`type`}")
    catch case e: JsonReaderException => Left(e.getMessage)
