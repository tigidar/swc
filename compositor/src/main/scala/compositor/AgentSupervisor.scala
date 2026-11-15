package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.{errno as libcErrno, signal as libcSignal}
import scala.scalanative.posix.errno.{EAGAIN, EINTR}
import scala.scalanative.posix.fcntl.{fcntl, F_GETFL, F_SETFL, F_SETFD, FD_CLOEXEC, O_NONBLOCK, O_CLOEXEC}
import scala.scalanative.posix.signal.{kill, SIGKILL, SIGPIPE}
import scala.scalanative.posix.string.strerror
import scala.scalanative.posix.sys.socket.{socket, connect, send as sendTo, shutdown as shutdownSocket, sockaddr, AF_UNIX, SOCK_STREAM, MSG_NOSIGNAL, SHUT_RDWR}
import scala.scalanative.posix.sys.un.sockaddr_un
import scala.scalanative.posix.sys.unOps.*
import scala.scalanative.posix.sys.wait.{waitpid, WNOHANG}
import scala.scalanative.posix.unistd.{fork, pipe2, dup2, close, read, write, _exit}
import scala.scalanative.libc.string as cstring
import scala.jdk.CollectionConverters.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.*

import core.chat.{AgentConfig, AgentExit, AgentLines, AgentRestarts}
import core.input.InputEvent
import core.ipc.{AgentCodec, AgentRequest}
import core.state.{EventHandler, InputHandler}
import kyo.Frame

/**
 * The agent child, supervised over two pipes. Spawned on the first
 * query (a JVM never asked costs nothing) with a **single** `fork` — unlike
 * a spawned client's double fork, the agent stays our direct child so its exit is
 * observable and we reap it here. stdin carries `query` / `cancel` lines,
 * stdout `ChatEvent` lines (the agent pipe codec); stderr is inherited (the
 * compositor's journal).
 *
 * Writes: `SIGPIPE` is ignored process-wide (`IpcServer.init`), so
 * a write to a dead agent fails with `EPIPE` instead of killing swc; plain
 * `pipe`s are kept (no `socketpair` + `MSG_NOSIGNAL`). Any failed write —
 * `EPIPE`, or `EAGAIN` from an agent that stopped reading — marks the agent
 * dead: it is `SIGKILL`ed and the read end's EOF reports the exit, so there
 * is one exit path.
 *
 * Exit: EOF on stdout → `waitpid(pid, WNOHANG)`, then from a wl timer every
 * 50 ms, never blocking the loop: the kernel closes a dying child's
 * fds before it becomes waitable. A child that closed stdout and still runs
 * after 0.5 s is `SIGKILL`ed; 2 s after that it is `not reaped` and left to the
 * process's exit. The reap's end gives the transcript line
 * `agent exited (status n)` and clears the pending id, unless a newer child
 * has taken over: that query is not the old pid's to end. The next query
 * respawns, also during a pending reap, under [[AgentRestarts]]: 3 restarts per
 * 60 s, then `agent restart limit` until the overlay is closed.
 *
 * With `agent.socket` set there is no child. The first query
 * `connect`s an `AF_UNIX` stream to the harness's `agent.sock` (a
 * socket-activated user unit, custody design §1) and the same codec, line
 * buffer, `cancel` and back-off run over that one fd. Writes use
 * `send(…, MSG_NOSIGNAL)`; a failed write `shutdown`s the socket, so — as
 * with the pipes — the read side's EOF is the one exit path. EOF, or a
 * connect that fails, is `agent unavailable (…)` in the transcript and
 * counts as a failure for the back-off: the next query reconnects as a
 * restart. `agent.command` stays the fallback for hosts without the unit
 * (chosen by config, never at run time: a socket that is down is reported,
 * not replaced by a fork).
 */
private[compositor] object AgentSupervisor:
  import Server.*
  import Log.logLine
  import Effects.executeEffect

  private var pid: Int                       = -1
  /** The connected `agent.sock` path; `toAgent == fromAgent` then. */
  private var peer: Option[String]           = None
  private var toAgent: CInt                  = -1
  private var fromAgent: CInt                = -1
  private var source: Ptr[WlEventSource]     = null
  private var lines: AgentLines              = AgentLines()
  private var hasExited: Boolean             = false
  private var restarts: AgentRestarts        = AgentRestarts()
  /** Children past stdout EOF that `waitpid` has not returned yet. */
  private var reaps: List[PendingReap]       = Nil
  private var reapTimer: Ptr[WlEventSource]  = null

  private val ReapPollMs: CInt      = 50
  private val ReapBudgetMs: Long    = 500L
  private val KilledBudgetMs: Long  = 2000L

  private final case class PendingReap(pid: Int, eofMs: Long, killedMs: Option[Long])

  private def nowMs: Long = System.nanoTime() / 1000000L

  private def live: Boolean = pid > 0 || peer.isDefined

  /** `ShellEffect.AgentQuery` with an agent configured. */
  def query(cfg: AgentConfig, id: Long, text: String): Unit =
    val ready =
      if live then true
      else
        val (allowed, next) = if hasExited then restarts.attempt(nowMs) else (true, restarts)
        restarts = next
        if !allowed then
          logLine(s"[agent] ${AgentRestarts.LimitMessage} (${AgentRestarts.Max} restarts in ${AgentRestarts.WindowMs / 1000} s)")
          Launcher.deliverLater(Vector(InputEvent.AgentNotice(AgentRestarts.LimitMessage, endsQuery = true)))
          false
        else cfg.socket match
          case Some(path) => open(path)
          case None       => spawnChild(cfg)
    if ready then send(AgentRequest.Query(id, text))

  private def spawnChild(cfg: AgentConfig): Boolean =
    spawn(cfg) match
      case Right(p) =>
        logLine(s"[agent] spawned pid $p: ${cfg.command.mkString(" ")}")
        true
      case Left(why) =>
        logLine(s"[agent] spawn failed: $why")
        Launcher.deliverLater(Vector(InputEvent.AgentNotice(s"agent spawn failed: $why", endsQuery = true)))
        false

  /** Connect to `agent.sock`; a failure is reported and counts for the back-off. */
  private def open(path: String): Boolean =
    connectTo(path) match
      case Right(fd) =>
        logLine(s"[agent] connected to $path (fd $fd)")
        true
      case Left(why) =>
        val message = s"agent unavailable ($why)"
        logLine(s"[agent] $path: $message")
        hasExited = true
        Launcher.deliverLater(Vector(InputEvent.AgentNotice(message, endsQuery = true)))
        false

  /** `ShellEffect.AgentCancel`: only meaningful to a running agent. */
  def cancel(id: Long): Unit =
    if live then send(AgentRequest.Cancel(id))

  /** `ShellEffect.HideChat`: closing the overlay lifts the restart limit. */
  def overlayClosed(): Unit =
    restarts = restarts.reset

  /**
   * Compositor shutdown: `SIGTERM` the child and any child with a reap pending,
   * close both pipes, remove the reap timer. A socket is only closed: the
   * harness outlives the session, and its credentials are wiped by
   * `agent.wipeCommand` (`ChatHandler.endSession`), not by us.
   */
  def shutdown(): Unit =
    peer.foreach(p => logLine(s"[agent] shutdown: closing $p"))
    if pid > 0 then
      logLine(s"[agent] shutdown: SIGTERM to pid $pid")
      kill(pid, libcSignal.SIGTERM)
      // Reaped if it went at once; otherwise init inherits it when we exit.
      waitpid(pid, null, WNOHANG)
    reaps.foreach { r =>
      logLine(s"[agent] shutdown: SIGTERM to pending pid ${r.pid}")
      kill(r.pid, libcSignal.SIGTERM)
      waitpid(r.pid, null, WNOHANG)
    }
    reaps = Nil
    if reapTimer != null then
      WaylandEventLoop.removeSource(reapTimer)
      reapTimer = null
    closePipes()
    pid = -1
    peer = None

  // ── connect ───────────────────────────────────────────────────────────

  private def connectTo(path: String): Either[String, CInt] =
    Zone:
      val fd = socket(AF_UNIX, SOCK_STREAM, 0)
      if fd < 0 then Left(s"socket: ${errorText(libcErrno.errno)}")
      else
        // Like the pipes: no later spawn inherits the connection.
        fcntl(fd, F_SETFD, FD_CLOEXEC)
        setNonBlocking(fd)
        val addr = alloc[sockaddr_un]()
        cstring.memset(addr.asInstanceOf[Ptr[Byte]], 0, sizeof[sockaddr_un].toUSize)
        addr.sun_family = AF_UNIX.toUShort
        cstring.strncpy(addr.sun_path.at(0), toCString(path), AgentConfig.MaxSocketPath.toUSize)
        // Non-blocking AF_UNIX connect completes at once or fails (EAGAIN: backlog full).
        if connect(fd, addr.asInstanceOf[Ptr[sockaddr]], sizeof[sockaddr_un].toUInt) < 0 then
          val err = libcErrno.errno
          close(fd)
          Left(s"connect: ${errorText(err)}")
        else
          peer = Some(path)
          toAgent = fd
          fromAgent = fd
          lines = AgentLines()
          source = WaylandEventLoop.addFd(wl_display_get_event_loop(display), fd, onReadable, null)
          Right(fd)

  private def errorText(err: CInt): String = fromCString(strerror(err))

  // ── spawn ─────────────────────────────────────────────────────────────

  private def spawn(cfg: AgentConfig): Either[String, Int] =
    Zone:
      // argv and envp are built before fork: the child only dup2s, execs or _exits.
      val argv = stackalloc[CString]((cfg.command.length + 1).toUSize)
      cfg.command.zipWithIndex.foreach((a, i) => argv(i) = toCString(a))
      argv(cfg.command.length) = null
      val overridden = cfg.env.map(_._1).toSet
      val envList = System.getenv().asScala.toList
        .filterNot((k, _) => overridden(k)) ++ cfg.env
      val envp = stackalloc[CString]((envList.length + 1).toUSize)
      envList.zipWithIndex.foreach { case ((k, v), i) => envp(i) = toCString(s"$k=$v") }
      envp(envList.length) = null

      // O_CLOEXEC on all four ends: dup2 onto 0/1 clears it for the child's
      // copies, and no later spawn inherits the agent's pipes.
      val in  = stackalloc[CInt](2) // child's stdin: [read, write]
      val out = stackalloc[CInt](2) // child's stdout: [read, write]
      if pipe2(in, O_CLOEXEC) != 0 then Left(s"pipe (errno ${libcErrno.errno})")
      else if pipe2(out, O_CLOEXEC) != 0 then
        val err = libcErrno.errno
        close(in(0)); close(in(1))
        Left(s"pipe (errno $err)")
      else
        val child = fork()
        if child == 0 then
          dup2(in(0), 0)
          dup2(out(1), 1)
          // An ignored SIGPIPE survives exec; the agent gets the default back.
          libcSignal.signal(SIGPIPE, libcSignal.SIG_DFL)
          AgentFfi.execvpe(argv(0), argv, envp)
          _exit(127)
        val err = libcErrno.errno
        close(in(0)); close(out(1))
        if child < 0 then
          close(in(1)); close(out(0))
          Left(s"fork (errno $err)")
        else
          pid = child
          toAgent = in(1)
          fromAgent = out(0)
          lines = AgentLines()
          setNonBlocking(toAgent)
          setNonBlocking(fromAgent)
          source = WaylandEventLoop.addFd(wl_display_get_event_loop(display), fromAgent, onReadable, null)
          Right(child)

  private def setNonBlocking(fd: CInt): Unit =
    val flags = fcntl(fd, F_GETFL, 0)
    if flags >= 0 then fcntl(fd, F_SETFL, flags | O_NONBLOCK)

  // ── write ─────────────────────────────────────────────────────────────

  private def send(r: AgentRequest): Unit =
    val bytes = (AgentCodec.encodeRequest(r) + "\n").getBytes("UTF-8")
    var off = 0
    var failed = 0
    while off < bytes.length && failed == 0 do
      val n =
        if peer.isDefined then sendTo(toAgent, bytes.at(off), (bytes.length - off).toUSize, MSG_NOSIGNAL).toInt
        else write(toAgent, bytes.at(off), (bytes.length - off).toUSize).toInt
      if n > 0 then off += n
      else if n < 0 && libcErrno.errno == EINTR then ()
      else failed = if n < 0 then libcErrno.errno else -1
    if failed != 0 && peer.isDefined then
      val why = if failed == EAGAIN then "not reading the socket" else s"send failed (errno $failed)"
      logLine(s"[agent] ${peer.get} $why; closing it")
      // The EOF that follows reports it and clears the pending query.
      shutdownSocket(toAgent, SHUT_RDWR)
    else if failed != 0 then
      val why = if failed == EAGAIN then "not reading its stdin" else s"write failed (errno $failed)"
      logLine(s"[agent] pid $pid $why; killing it")
      // The EOF that follows reports the exit and clears the pending query.
      kill(pid, SIGKILL)

  // ── read ──────────────────────────────────────────────────────────────

  private val onReadable: CFuncPtr3[CInt, CUnsignedInt, Ptr[Byte], CInt] =
    (fd: CInt, _mask: CUnsignedInt, _data: Ptr[Byte]) =>
      // One read per callback; the loop is level-triggered, so the
      // rest of a fast producer's bytes wake it again.
      val buf = new Array[Byte](4096)
      val n = read(fd, buf.at(0), buf.length.toUSize).toInt
      if n > 0 then
        val (complete, rest) = lines.feed(buf.take(n))
        lines = rest
        complete.foreach(deliverLine)
      else if n == 0 then
        exited()
      else if libcErrno.errno != EAGAIN && libcErrno.errno != EINTR then
        // Anything other than drained-for-now or interrupted is as good as EOF.
        exited()
      0

  private def deliverLine(line: String): Unit =
    AgentCodec.parseEvent(line) match
      case Right(e) => dispatch(InputEvent.Chat(e))
      case Left(why) =>
        logLine(s"[agent] undecodable line (${line.take(80)}): $why")
        dispatch(InputEvent.AgentNotice(s"agent: undecodable line: ${line.take(60)}", endsQuery = false))

  /** Fd callbacks are their own pipeline, like `IpcServer`'s. */
  private def dispatch(e: InputEvent): Unit =
    val (ns, effs, _) = EventHandler.run(config, wm)(InputHandler.handle(e))
    commitState(ns)
    effs.foreach(executeEffect)

  // ── exit ──────────────────────────────────────────────────────────────

  private def exited(): Unit =
    peer match
      case Some(path) => disconnected(path)
      case None       => childExited()

  /** EOF on `agent.sock` — the harness went away or closed us. */
  private def disconnected(path: String): Unit =
    closePipes()
    peer = None
    hasExited = true
    val message = "agent unavailable (connection closed)"
    logLine(s"[agent] $path: $message")
    dispatch(InputEvent.AgentNotice(message, endsQuery = true))

  private def childExited(): Unit =
    val p = pid
    closePipes()
    pid = -1
    hasExited = true
    reaps = reaps :+ PendingReap(p, nowMs, None)
    pollReaps()

  private val onReapTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (_data: Ptr[Byte]) =>
      pollReaps()
      0

  /** One `WNOHANG` round over every pending reap; the timer goes on while any is left. */
  private def pollReaps(): Unit =
    val now = nowMs
    val status = stackalloc[CInt]()
    val (waiting, ended) = reaps.partitionMap { r =>
      !status = 0
      val reaped = waitpid(r.pid, status, WNOHANG)
      if reaped == r.pid then Right(r.pid -> AgentExit.message(!status))
      else if reaped != 0 then Right(r.pid -> "agent exited (status unknown)")
      else r.killedMs match
        case None if now - r.eofMs >= ReapBudgetMs =>
          logLine(s"[agent] pid ${r.pid} closed stdout but is still running; killing it")
          kill(r.pid, SIGKILL)
          Left(r.copy(killedMs = Some(now)))
        case Some(at) if now - at >= KilledBudgetMs =>
          logLine(s"[agent] pid ${r.pid}: not reaped")
          Right(r.pid -> "agent exited (status unknown)")
        case _ => Left(r)
    }
    reaps = waiting
    if waiting.nonEmpty then
      if reapTimer == null then
        reapTimer = WaylandEventLoop.addTimer(wl_display_get_event_loop(display), onReapTimer, null)
      WaylandEventLoop.timerUpdate(reapTimer, ReapPollMs)
    ended.foreach { (p, message) =>
      logLine(s"[agent] pid $p: $message")
      // A live agent means the pending id, if any, is a newer child's query.
      dispatch(InputEvent.AgentNotice(message, endsQuery = !live))
    }

  private def closePipes(): Unit =
    if source != null then
      WaylandEventLoop.removeSource(source)
      source = null
    if toAgent >= 0 then close(toAgent)
    if fromAgent >= 0 && fromAgent != toAgent then close(fromAgent)
    toAgent = -1
    fromAgent = -1
    lines = AgentLines()
