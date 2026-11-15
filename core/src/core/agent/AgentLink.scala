package core.agent

import core.ipc.{AgentCodec, AgentRequest, ChatEvent, GraphSnapshot}

/** A harness session, the `session` of the wire. Opaque to the window: only the harness makes one. */
opaque type SessionId = String

object SessionId:
  def apply(id: String): SessionId = id
  extension (id: SessionId) def value: String = id

/**
 * What the agentica window needs from its agent transport
 * (agentica-window design §2, operator round 2 item 3). Pure seam; the one
 * shell is `agentui.SocketLink`.
 */
trait AgentLink:
  def send(r: AgentRequest): Unit
  /** Drained once per loop iteration. */
  def poll(): Vector[LinkEvent]

enum LinkEvent:
  case Event(e: ChatEvent)
  /** The agent answered the window's `hello`. */
  case Hello(v: Int, features: List[String])
  /** The harness answered an `open`. */
  case Opened(id: Long, session: SessionId)
  /** The harness's `graph` line. */
  case Graph(graph: GraphSnapshot)
  /** EOF, or a read or write that failed: the link is down until the next connect. */
  case Disconnected
  /** A line the decoder rejected; reading continues. */
  case Malformed(reason: String)

object AgentLink:

  /**
   * One complete line through `AgentCodec.parseEvent`. `Left` is a line the
   * shell logs and ignores: a blank one, or an unknown `type` (additive
   * protocol growth, design §5). `hello`, `opened` and
   * `graph` are the lines of no [[ChatEvent]] type the window reads. jsoniter appends a hex dump of the untrusted
   * input to its message; only the first line is kept.
   */
  def decode(line: String): Either[String, LinkEvent] =
    if line.trim.isEmpty then Left("blank line")
    else
      AgentCodec.parseEvent(line) match
        case Right(e) => Right(LinkEvent.Event(e))
        case Left(why) =>
          val reason = why.takeWhile(_ != '\n')
          if reason.contains("discriminator") then
            AgentCodec.parseHello(line).map(h => LinkEvent.Hello(h.v, h.features))
              .orElse(AgentCodec.parseOpened(line).map(o => LinkEvent.Opened(o.id, o.session)))
              .orElse(AgentCodec.parseGraph(line).map(LinkEvent.Graph(_)))
              .left.map(_ => s"unknown type ($reason)")
          else Right(LinkEvent.Malformed(reason))
