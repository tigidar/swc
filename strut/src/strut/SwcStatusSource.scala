package strut

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.{errno, stdio, string}
import scala.scalanative.posix.sys.socket.{socket, connect, send, AF_UNIX, SOCK_STREAM, sockaddr}
import scala.scalanative.posix.sys.un.sockaddr_un
import scala.scalanative.posix.sys.unOps.*
import scala.scalanative.posix.unistd.{read, close}

import swc.ipc.{IpcCodec, Sockets, Subscribe}
import core.panel.{SessionStatus, StatusFeed, StatusFrame, StatusSource, Subscription}

/**
 * The swc adapter of the `StatusSource` port: one `subscribe`
 * connection to `$XDG_RUNTIME_DIR/` + [[Sockets.Observe]] (the
 * read-only socket, ADR compositor-adr-0003 decision 8),
 * whose frames are pushed on every status change — no polling. It writes
 * exactly one line per connection, `subscribe`, and never forwards a command.
 * Every frame goes through [[core.panel.StatusFrames.classify]]: a `Fatal`
 * one (denied, err, no tier) drops the connection like an EOF. The poll loop owns the fd:
 * it polls [[fd]], calls [[onReadable]] when it is readable, and calls
 * [[onTick]] once a second so a missing or restarted compositor is
 * reconnected to every [[RetryTicks]] ticks. Disconnected, [[current]] is
 * empty and the workspace widget disappears; nothing here is fatal.
 */
final class SwcStatusSource(runtimeDir: String) extends StatusSource:

  private val socketPath = s"$runtimeDir/${Sockets.Observe}"

  /** Ticks between connection attempts while disconnected (~5 s at 1 Hz). */
  private val RetryTicks = 5
  private val BufSize    = 4096
  /** Linux `MSG_NOSIGNAL`: a peer that hung up must not SIGPIPE the panel. */
  private val MsgNoSignal = 0x4000

  private var sock: CInt              = -1
  private var feed: StatusFeed        = StatusFeed()
  private var status: SessionStatus   = SessionStatus.Empty
  private var listeners: Vector[SessionStatus => Unit] = Vector.empty
  private var sinceAttempt            = RetryTicks
  /** Log a failed connect once per outage, not every retry. */
  private var reportedMiss            = false
  /** The first `Status` of a connection logs the tier it was served on. */
  private var announced               = false

  def current: SessionStatus = status

  def subscribe(f: SessionStatus => Unit): Subscription =
    listeners = listeners :+ f
    () => listeners = listeners.filterNot(_ eq f)

  /** The subscription socket for `strut_poll`, or -1 while disconnected. */
  def fd: CInt = sock

  /** First connection attempt, at start-up; a miss is retried from [[onTick]]. */
  def start(): Unit =
    sinceAttempt = 0
    tryConnect()

  /** Connect now if disconnected and a retry is due. */
  def onTick(): Unit =
    if sock < 0 then
      sinceAttempt += 1
      if sinceAttempt >= RetryTicks then
        sinceAttempt = 0
        tryConnect()

  /** One `read(2)` — the poll is level-triggered, so leftover bytes wake it again. */
  def onReadable(): Unit =
    if sock >= 0 then
      val buf = stackalloc[Byte](BufSize)
      val n   = read(sock, buf, BufSize.toUSize).toInt
      if n <= 0 then disconnect("compositor closed the status subscription")
      else
        val chunk = new Array[Byte](n)
        var i = 0
        while i < n do
          chunk(i) = buf(i)
          i += 1
        val (next, frames) = feed.feed(chunk)
        feed = next
        frames.foreach { frame =>
          if sock >= 0 then frame match
            case StatusFrame.Status(s, tier) =>
              if !announced then
                announced = true
                log(s"status source: subscribed on ${Sockets.Observe} tier=${tier.wireName}")
              publish(s)
            case StatusFrame.Ignore(_)  => ()
            case StatusFrame.Fatal(why) =>
              log(s"status source: $why")
              disconnect("dropped the status subscription")
        }

  private def publish(s: SessionStatus): Unit =
    if s != status then
      status = s
      listeners.foreach(_(s))

  private def tryConnect(): Unit =
    val fd = socket(AF_UNIX, SOCK_STREAM, 0)
    if fd >= 0 then
      val ok = Zone:
        val addr = alloc[sockaddr_un]()
        string.memset(addr.asInstanceOf[Ptr[Byte]], 0, sizeof[sockaddr_un])
        addr.sun_family = AF_UNIX.toUShort
        string.strncpy(addr.sun_path.at(0), toCString(socketPath), 107.toUSize)
        connect(fd, addr.asInstanceOf[Ptr[sockaddr]], sizeof[sockaddr_un].toUInt) == 0 &&
          sendAll(fd, toCString(IpcCodec.encodeCommand(Subscribe) + "\n"))
      if ok then
        sock = fd
        feed = StatusFeed()
        reportedMiss = false
        announced = false
        log(s"status: subscribed to $socketPath")
      else
        val e = errno.errno
        close(fd)
        if !reportedMiss then
          reportedMiss = true
          log(s"status: cannot subscribe to $socketPath (errno $e); retrying every ${RetryTicks}s")

  private def sendAll(fd: CInt, line: CString): Boolean =
    val len  = string.strlen(line).toLong
    var sent = 0L
    while sent < len && sent >= 0 do
      val r = send(fd, (line + sent).asInstanceOf[Ptr[Byte]], (len - sent).toUSize, MsgNoSignal).toLong
      sent = if r <= 0 then -1L else sent + r
    sent == len

  private def disconnect(why: String): Unit =
    close(sock)
    sock = -1
    sinceAttempt = 0
    log(s"status: $why")
    publish(SessionStatus.Empty)

  private def log(msg: String): Unit =
    Zone:
      stdio.fprintf(stdio.stderr, c"[strut] %s\n", toCString(msg))
