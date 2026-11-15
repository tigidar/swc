package agentui

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.{errno as libcErrno, string as cstring}
import scala.scalanative.posix.errno.{EAGAIN, EINTR}
import scala.scalanative.posix.fcntl.{fcntl, F_GETFL, F_SETFL, F_SETFD, FD_CLOEXEC, O_NONBLOCK}
import scala.scalanative.posix.sys.socket.{socket, connect as connectTo, send as sendTo, shutdown, sockaddr, AF_UNIX, SOCK_STREAM, MSG_NOSIGNAL, SHUT_RDWR}
import scala.scalanative.posix.sys.un.sockaddr_un
import scala.scalanative.posix.sys.unOps.*
import scala.scalanative.posix.unistd.{close, read}

import core.agent.{AgentLink, LineReader, LinkEvent}
import core.chat.AgentConfig
import core.ipc.{AgentCodec, AgentRequest}

/**
 * The window's one transport (agentica-window design §2, operator
 * round 2 item 3): an `AF_UNIX` stream to the harness's socket-activated
 * `agent.sock`, non-blocking, one more fd in the `poll` loop. The window starts
 * nothing: an absent or refusing socket is "not enabled" and the shell calls
 * [[connect]] again on its timer.
 *
 * Writes use `MSG_NOSIGNAL`. A failed write `shutdown`s the socket, so the read
 * side's EOF is the one way down (the `AgentSupervisor` rule).
 *
 * [[poll]] hands out at most [[SocketLink.MaxLinesPerPoll]] lines and stops
 * reading while that many wait, so an unread socket blocks a flooding agent.
 * Lines already read do not wake `poll(2)`: the shell asks [[backlog]] for a
 * zero timeout.
 *
 * A line per `send`, in the order given. What makes it session-aware
 * is that order: `ChatWindow.connected` hands `Main` the `hello` and the `open` or
 * `attach` for this link's first lines, and no query until that is answered.
 */
final class SocketLink(path: Option[String], log: String => Unit) extends AgentLink:

  private var fd: CInt = -1
  private var reader = LineReader()
  private var queue = Vector.empty[Either[LinkEvent.Malformed, String]]
  private var eof = false
  private val chunk = new Array[Byte](SocketLink.ChunkBytes)

  def isConnected: Boolean = fd >= 0

  /** The fd for the `poll` loop, -1 while down (`poll(2)` ignores it). */
  def pollFd: CInt = fd

  /** More to hand out without `poll(2)` having anything to say about it. */
  def backlog: Boolean = queue.nonEmpty || eof

  /** One attempt; true when the link is newly up. Failure is the normal "not enabled" state, not logged. */
  def connect(): Boolean =
    path match
      case Some(p) if !isConnected && p.getBytes("UTF-8").length <= AgentConfig.MaxSocketPath => open(p)
      case _ => false

  private def open(p: String): Boolean =
    Zone:
      val s = socket(AF_UNIX, SOCK_STREAM, 0)
      if s < 0 then false
      else
        fcntl(s, F_SETFD, FD_CLOEXEC)
        val flags = fcntl(s, F_GETFL, 0)
        if flags >= 0 then fcntl(s, F_SETFL, flags | O_NONBLOCK)
        val addr = alloc[sockaddr_un]()
        cstring.memset(addr.asInstanceOf[Ptr[Byte]], 0, sizeof[sockaddr_un].toUSize)
        addr.sun_family = AF_UNIX.toUShort
        cstring.strncpy(addr.sun_path.at(0), toCString(p), AgentConfig.MaxSocketPath.toUSize)
        // Non-blocking AF_UNIX connect completes at once or fails (EAGAIN: backlog full).
        if connectTo(s, addr.asInstanceOf[Ptr[sockaddr]], sizeof[sockaddr_un].toUInt) < 0 then
          close(s)
          false
        else
          fd = s
          reader = LineReader()
          queue = Vector.empty
          eof = false
          log(s"link: socket $p")
          true

  def send(r: AgentRequest): Unit =
    if isConnected then
      val bytes = (AgentCodec.encodeRequest(r) + "\n").getBytes("UTF-8")
      var off = 0
      var failed = false
      while off < bytes.length && !failed do
        val n = sendTo(fd, bytes.at(off), (bytes.length - off).toUSize, MSG_NOSIGNAL).toInt
        if n > 0 then off += n
        else if n < 0 && libcErrno.errno == EINTR then ()
        else failed = true
      if failed then
        log(s"link: send failed (errno ${libcErrno.errno}); closing the socket")
        shutdown(fd, SHUT_RDWR)

  def poll(): Vector[LinkEvent] =
    if !isConnected then Vector.empty
    else
      fill()
      val (now, later) = queue.splitAt(SocketLink.MaxLinesPerPoll)
      queue = later
      val events = now.flatMap {
        case Left(malformed) =>
          log(s"link: ${malformed.reason}")
          Some(malformed)
        case Right(line) =>
          AgentLink.decode(line) match
            case Right(e @ LinkEvent.Malformed(reason)) =>
              log(s"link: undecodable line: $reason")
              Some(e)
            case Right(e @ LinkEvent.Graph(g)) =>
              // The line's size and form, so a log tells a delta from a whole snapshot.
              log(s"link: graph ${line.getBytes("UTF-8").length} bytes, ${g.nodes.length} nodes${if g.delta then ", delta" else ""}")
              Some(e)
            case Right(e) => Some(e)
            case Left(ignored) =>
              log(s"link: ignored: $ignored")
              None
      }
      if queue.isEmpty && eof then
        close(fd)
        fd = -1
        eof = false
        log("link: disconnected")
        events :+ LinkEvent.Disconnected
      else events

  private def fill(): Unit =
    var reading = !eof && queue.length < SocketLink.MaxLinesPerPoll
    while reading do
      val n = read(fd, chunk.at(0), chunk.length.toUSize).toInt
      if n > 0 then
        val (next, out) = reader.feed(chunk.take(n))
        reader = next
        queue = queue ++ out
        reading = queue.length < SocketLink.MaxLinesPerPoll
      else if n == 0 then
        eof = true
        reading = false
      else if libcErrno.errno == EINTR then ()
      else
        // EAGAIN: drained for now. Anything else is as good as EOF.
        eof = libcErrno.errno != EAGAIN
        reading = false

object SocketLink:
  val RetryMs         = 2000
  val MaxLinesPerPoll = 64
  val ChunkBytes      = 4096
