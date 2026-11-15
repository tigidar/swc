package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{stdio, stdlib, string}
import scala.scalanative.unsigned.*
import scala.scalanative.posix.sys.socket.{socket, bind, listen, accept, sockaddr, socklen_t, AF_UNIX, SOCK_STREAM}
import scala.scalanative.posix.sys.un.sockaddr_un
import scala.scalanative.posix.sys.unOps.*
import scala.scalanative.posix.sys.stat.{umask, chmod}
import scala.scalanative.posix.unistd.{read, write, close, unlink, getuid}
import scala.scalanative.posix.fcntl.{fcntl, F_GETFL, F_SETFL, F_SETFD, FD_CLOEXEC, O_NONBLOCK}
import scala.scalanative.posix.{errno, signal as posixSignal}

import compositor.ffi.{WlEventLoop, WlEventSource, WaylandEventLoop, Helpers}
import core.ipc.*
import swc.ipc.*
import core.resource.ResourceScope
import core.state.{CompositorState, EventHandler, ShellEffect}
import core.output.ConfigReload
import kyo.*

// ── Socket helpers using Scala Native posixlib ──────────────────────────────

private object IpcSocket:

  /** Create, bind, and listen on a Unix domain socket. Returns fd or -1. */
  def createServer(path: String)(using Zone): CInt =
    val pathCStr = toCString(path)
    unlink(pathCStr)

    val fd = socket(AF_UNIX, SOCK_STREAM, 0)
    if fd < 0 then return -1
    // Without FD_CLOEXEC a spawned process inherits this
    // listener's fd, so a later subscriber connecting through the child's
    // copy never gets the EOF that swc's own exit sends on its copy.
    fcntl(fd, F_SETFD, FD_CLOEXEC)

    val addr = alloc[sockaddr_un]()
    string.memset(addr.asInstanceOf[Ptr[Byte]], 0, sizeof[sockaddr_un].toUSize)
    addr.sun_family = AF_UNIX.toUShort
    string.strncpy(addr.sun_path.at(0), pathCStr, 107.toUSize)

    // fchmod on a socket fd does not change the bound path's inode on Linux,
    // so bind is bracketed by a restrictive umask and chmod is a second guard
    // against whatever umask the compositor was launched with.
    val previousMask = umask(0x3F.toUInt) // 0o077
    val bindResult   = bind(fd, addr.asInstanceOf[Ptr[sockaddr]], sizeof[sockaddr_un].toUInt)
    umask(previousMask)
    if bindResult < 0 then
      close(fd); return -1

    if chmod(pathCStr, 0x180.toUInt) < 0 then // 0o600
      close(fd); unlink(pathCStr); return -1
    stdio.fprintf(stdio.stderr, c"[ipc] socket mode 600\n")

    if listen(fd, 16) < 0 then
      close(fd); return -1

    val flags = fcntl(fd, F_GETFL, 0)
    if flags < 0 || fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0 then
      close(fd); return -1

    fd

  /** Accept a client connection. Returns client fd or -1. */
  def acceptClient(serverFd: CInt): CInt =
    val fd = accept(serverFd, null, null)
    if fd < 0 then return -1
    // Same reasoning as the listener fd — a subscriber's
    // accepted fd must not survive into a spawned process.
    fcntl(fd, F_SETFD, FD_CLOEXEC)
    val flags = fcntl(fd, F_GETFL, 0)
    if flags >= 0 then fcntl(fd, F_SETFL, flags | O_NONBLOCK)
    fd

  /** The three outcomes of [[writeLine]]: the frame went out
    * whole; it would have blocked and nothing was written, so the frame is
    * simply dropped; or some but not all of it went out, which cannot be
    * resumed on a line-oriented protocol — the connection must close.
    */
  enum WriteResult:
    case Written
    case WouldBlock
    case ShortWrite

  /** Write a line and its newline in one buffer, with one `write` call, so a
    * frame that fits on the wire goes out whole or not at all — never split
    * across two syscalls, which is how two frames end up joined on one line.
    */
  def writeLine(fd: CInt, line: CString): WriteResult =
    val len   = string.strlen(line)
    val total = len + 1.toUSize
    val buf   = stackalloc[Byte](total)
    string.memcpy(buf, line.asInstanceOf[Ptr[Byte]], len)
    !(buf + len.toLong) = '\n'.toByte
    val r = write(fd, buf, total)
    if r < 0 then
      val e = errno.errno
      if e == errno.EAGAIN || e == errno.EWOULDBLOCK then WriteResult.WouldBlock
      else WriteResult.ShortWrite
    else if r.toUSize == total then WriteResult.Written
    else WriteResult.ShortWrite

  /** Close server fd and remove socket file. */
  def closeServer(fd: CInt, path: String)(using Zone): Unit =
    close(fd)
    unlink(toCString(path))

// ── IPC Server ──────────────────────────────────────────────────────────────

object IpcServer:

  private var loop: Ptr[WlEventLoop] = null
  // One listening fd per tier socket (swc.sock / swc-ctl.sock /
  // swc-ro.sock), paired with its path for shutdown's unlink.
  private var serverFds: List[(CInt, String)] = Nil
  // Each client gets a ResourceScope that pairs fd + event source cleanup
  private var clientScopes: Map[CInt, ResourceScope] = Map.empty

  // Listening fd -> (socket file name, the tier it grants).
  // Client fd -> the same pair plus its SO_PEERCRED pid, read once
  // on accept. Lookups go by fd — the wl callback `data` pointer stays null.
  private var listeners: Map[CInt, (String, Capability)] = Map.empty
  private var clients: Map[CInt, (String, Capability, CInt)] = Map.empty

  // The bytes of a client's line so far, until its newline or EOF.
  private var pendingLines: Map[CInt, Vector[Byte]] = Map.empty

  // A subscriber fd that is currently dropping frames (write would
  // block) maps to the count of frames dropped since it started; absent
  // means not currently lagging. Dropped in `closeClient`.
  private var laggingCounts: Map[CInt, Int] = Map.empty

  // The lagging subscribers that dropped at least one status frame,
  // so they hold a wrong status. A subscriber that dropped only alarm frames
  // is not in here: dropped alarms are not replayed.
  private var droppedStatus: Set[CInt] = Set.empty

  // A client's source, kept to poll for writable while it lags.
  private var clientSources: Map[CInt, Ptr[WlEventSource]] = Map.empty

  // Clients that sent `subscribe` and are kept open past their
  // first response. Every entry here is also a key in clientScopes.
  private var subscribers: Set[CInt] = Set.empty

  // The last frame actually broadcast to subscribers, so a run of
  // state-committing events that don't change the status bar emits nothing.
  private var lastPublished: Option[StatusResponse] = None

  // `statusOf` reads only outputOrder/outputs/focusedOutput/scratch;
  // skips rebuilding StatusResponse on every commit (e.g. a pointer motion
  // that `copy`s none of those fields) when none of them changed by reference.
  private val statusCache = new StatusCache()

  // The socket files that are refusing clients now, for the one line
  // at each end of a refusal.
  private var refusingFiles: Set[String] = Set.empty

  // A client that has sent no complete line -> its accept time. One
  // timer serves them all, armed only while this is non-empty.
  private var awaitingLine: Map[CInt, Int] = Map.empty
  private var lineDeadlineTimer: Ptr[WlEventSource] = null

  // A listener's source, kept to stop and restart its polling when
  // `accept` fails. `acceptFailing` holds the listeners whose failure is logged
  // and has not ended, so a failure that lasts gets one line.
  private var listenerSources: Map[CInt, Ptr[WlEventSource]] = Map.empty
  private var pausedListeners: Set[CInt] = Set.empty
  private var acceptFailing: Set[CInt] = Set.empty
  private var acceptPauseTimer: Ptr[WlEventSource] = null

  private inline val AcceptPauseMs   = 1000
  private inline val WlEventReadable = 1
  private inline val WlEventWritable = 2
  private inline val WlEventHangup   = 4
  private inline val WlEventError    = 8

  private inline def withZone[A](inline f: Zone ?=> A): A =
    val z = Zone.open()
    try f(using z) finally z.close()

  def init(eventLoop: Ptr[WlEventLoop], grants: List[(String, Capability)]): Unit =
    loop = eventLoop

    // A subscriber that vanishes mid-stream makes the next write()
    // to its fd raise SIGPIPE; the default action is to terminate the
    // process, which a dead status-bar client must never do.
    posixSignal.signal(posixSignal.SIGPIPE, posixSignal.SIG_IGN)

    val runtimeDirPtr = stdlib.getenv(c"XDG_RUNTIME_DIR")
    if runtimeDirPtr == null then
      stdio.fprintf(stdio.stderr, c"[ipc] XDG_RUNTIME_DIR not set; IPC socket disabled\n")
      return

    val runtimeDir = fromCString(runtimeDirPtr)

    // Made here, not on the first failure: the loop's timerfd needs a free fd.
    lineDeadlineTimer = WaylandEventLoop.addTimer(loop, onLineDeadline, null)
    acceptPauseTimer = WaylandEventLoop.addTimer(loop, onAcceptPauseEnd, null)

    // A default socket this config turns off never gets a
    // listener; unlink any stale file a previous run left behind so nothing
    // can connect to it.
    val grantedFiles = grants.map(_._1).toSet
    Sockets.defaults.foreach { case (file, _) =>
      if !grantedFiles.contains(file) then
        withZone {
          unlink(toCString(s"$runtimeDir/$file"))
          stdio.fprintf(stdio.stderr, c"[ipc] %s off (config)\n", toCString(file))
        }
    }

    // One socket per tier, in list order. A socket that fails to
    // create is logged and skipped — the others still start.
    grants.foreach { case (file, tier) =>
      val path = s"$runtimeDir/$file"
      val fd   = withZone { IpcSocket.createServer(path) }
      if fd == -1 then
        withZone { stdio.fprintf(stdio.stderr, c"[ipc] failed to create %s\n", toCString(path)) }
      else
        serverFds = (fd, path) :: serverFds
        listeners = listeners + (fd -> (file, tier))
        listenerSources = listenerSources + (fd -> WaylandEventLoop.addFd(loop, fd, onServerReadable, null))
        withZone {
          stdio.fprintf(stdio.stderr, c"[ipc] listening on %s tier=%s\n", toCString(path), toCString(tier.wireName))
        }
    }

  def shutdown(): Unit =
    serverFds.foreach { case (fd, path) => withZone { IpcSocket.closeServer(fd, path) } }
    serverFds = Nil

  // ── Callbacks ─────────────────────────────────────────────────────────────

  private val onServerReadable: CFuncPtr3[CInt, CUnsignedInt, Ptr[Byte], CInt] =
    (fd: CInt, _mask: CUnsignedInt, _data: Ptr[Byte]) =>
      val clientFd = IpcSocket.acceptClient(fd)
      if clientFd == -1 then acceptFailed(fd, errno.errno)
      else
        val peerUid = Helpers.helper_peer_uid(clientFd)
        if peerUid != getuid().toInt then
          val peerPid         = Helpers.helper_peer_pid(clientFd)
          val (file, granted) = listeners(fd)
          close(clientFd)
          raise(Alarm(Alarm.IpcPeerUid, file, granted, peerPid, detail = Some(s"uid=$peerUid")))
        else
          val (file, granted) = listeners(fd)
          IpcClientLimits.arrival(clientCount(file), refusingFiles.contains(file)) match
            case IpcClientLimits.Arrival.Refuse(logStart) =>
              close(clientFd)
              if logStart then
                refusingFiles = refusingFiles + file
                Log.logLine(s"[ipc] $file: ${IpcClientLimits.MaxClientsPerSocket} clients, refusing")
            case IpcClientLimits.Arrival.Admit =>
              val source = WaylandEventLoop.addFd(loop, clientFd, onClientReadable, null)
              // A source holds a dup of the fd, so a client uses two.
              // With one fd left, `accept` works and this does not.
              if source == null then
                val e = errno.errno
                close(clientFd)
                pauseListener(fd, e)
              else
                if acceptFailing.contains(fd) then
                  acceptFailing = acceptFailing - fd
                  Log.logLine(s"[ipc] $file: accept works again")
                val peerPid = Helpers.helper_peer_pid(clientFd)
                val scope   = ResourceScope()
                scope.onClose(close(clientFd))
                scope.onClose(WaylandEventLoop.removeSource(source))
                clientScopes = clientScopes + (clientFd -> scope)
                clientSources = clientSources + (clientFd -> source)
                clients = clients + (clientFd -> (file, granted, peerPid))
                awaitingLine = awaitingLine + (clientFd -> WaylandEventLoop.nowMsec().toInt)
                armLineDeadline()
      0

  private def clientCount(file: String): Int = clients.values.count(_._1 == file)

  /** `EAGAIN` and the like are a connection that went away: nothing
    * to do. Anything else (`EMFILE`, `ENFILE`) leaves the listener readable, and
    * the level-triggered loop would call `accept` again at once, so its polling
    * stops for `AcceptPauseMs`.
    */
  private def acceptFailed(fd: CInt, e: CInt): Unit =
    if e != errno.EAGAIN && e != errno.EWOULDBLOCK && e != errno.ECONNABORTED && e != errno.EINTR then
      pauseListener(fd, e)

  private def pauseListener(fd: CInt, e: CInt): Unit =
    if !acceptFailing.contains(fd) then
      acceptFailing = acceptFailing + fd
      Log.logLine(s"[ipc] ${listeners(fd)._1}: accept failed, errno $e, stops polling until it works again")
    WaylandEventLoop.fdUpdate(listenerSources(fd), 0.toUInt)
    if pausedListeners.isEmpty then WaylandEventLoop.timerUpdate(acceptPauseTimer, AcceptPauseMs)
    pausedListeners = pausedListeners + fd

  private val onAcceptPauseEnd: CFuncPtr1[Ptr[Byte], CInt] =
    (_: Ptr[Byte]) =>
      pausedListeners.foreach(fd => WaylandEventLoop.fdUpdate(listenerSources(fd), WlEventReadable.toUInt))
      pausedListeners = Set.empty
      0

  private def armLineDeadline(): Unit =
    val wake = IpcClientLimits.nextWakeMs(awaitingLine, WaylandEventLoop.nowMsec().toInt)
    WaylandEventLoop.timerUpdate(lineDeadlineTimer, wake.getOrElse(0))

  private def lineArrivedOrGone(fd: CInt): Unit =
    if awaitingLine.contains(fd) then
      awaitingLine = awaitingLine - fd
      armLineDeadline()

  /** A partial line is dropped with its client, not run. */
  private val onLineDeadline: CFuncPtr1[Ptr[Byte], CInt] =
    (_: Ptr[Byte]) =>
      IpcClientLimits.expired(awaitingLine, WaylandEventLoop.nowMsec().toInt).foreach { fd =>
        val (file, _, peerPid) = clients(fd)
        Log.logLine(s"[ipc] $file: pid $peerPid: no complete line in ${IpcClientLimits.LineDeadlineMs / 1000} s, closed")
        closeClient(fd)
      }
      armLineDeadline()
      0

  /** Close the client's ResourceScope (removes event source, then closes fd).
    * Also drops it from `subscribers` if it was one, logging the
    * close — an ordinary one-shot command close is not logged. `partialFrame`
    * names the reason when the close follows a short write that
    * cannot be resumed, instead of the plain close line. */
  private def closeClient(fd: CInt, partialFrame: Boolean = false): Unit =
    if subscribers.contains(fd) then
      if partialFrame then stdio.fprintf(stdio.stderr, c"[ipc] subscriber %d closed: partial frame\n", fd)
      else stdio.fprintf(stdio.stderr, c"[ipc] subscriber %d closed\n", fd)
    clientScopes.get(fd).foreach(_.close())
    clientScopes = clientScopes - fd
    subscribers = subscribers - fd
    val file = clients.get(fd).map(_._1)
    clients = clients - fd
    pendingLines = pendingLines - fd
    laggingCounts = laggingCounts - fd
    droppedStatus = droppedStatus - fd
    clientSources = clientSources - fd
    lineArrivedOrGone(fd)
    file.filter(f => IpcClientLimits.refusalEnds(clientCount(f), refusingFiles.contains(f))).foreach { f =>
      refusingFiles = refusingFiles - f
      Log.logLine(s"[ipc] $f: below ${IpcClientLimits.MaxClientsPerSocket} clients, no longer refusing")
    }

  private inline val ReadBytes = 4096

  private val onClientReadable: CFuncPtr3[CInt, CUnsignedInt, Ptr[Byte], CInt] =
    (fd: CInt, mask: CUnsignedInt, _data: Ptr[Byte]) =>
      // One read per callback; the loop is level-triggered, so the
      // rest of the bytes wake it again.
      val buf = stackalloc[Byte](ReadBytes.toUSize)
      val r   = read(fd, buf, ReadBytes.toUSize).toInt
      if r < 0 then
        val e = errno.errno
        if e != errno.EAGAIN && e != errno.EWOULDBLOCK && e != errno.EINTR then closeClient(fd)
      else if r == 0 then
        IpcLineBuffer.atEof(pendingLines.getOrElse(fd, IpcLineBuffer.empty)) match
          case Some(line) => runLine(fd, line)
          case None       => closeClient(fd)
      // A subscriber has sent its one command: its bytes are ignored, the read
      // only sees it go away.
      else if !subscribers.contains(fd) then
        val chunk = Vector.tabulate(r)(i => !(buf + i))
        IpcLineBuffer.feed(pendingLines.getOrElse(fd, IpcLineBuffer.empty), chunk) match
          case IpcLineBuffer.Fed.Pending(bytes) => pendingLines = pendingLines + (fd -> bytes)
          case IpcLineBuffer.Fed.Line(line)     => runLine(fd, line)
          case IpcLineBuffer.Fed.TooLong        => rejectTooLong(fd)
      // After the read, so a subscriber that went away closes as
      // before. A hang-up with bytes still to read wakes the loop again.
      if (mask.toInt & WlEventWritable) != 0 && (mask.toInt & (WlEventHangup | WlEventError)) == 0
        && laggingCounts.contains(fd)
      then catchUp(fd)
      0

  private def rejectTooLong(fd: CInt): Unit =
    val (socketFile, granted, peerPid) = clients(fd)
    withZone {
      val reply = Err("line too long (max 4095 bytes)")
      IpcSocket.writeLine(fd, toCString(IpcCodec.encodeEnvelope(Envelope(granted, reply))))
    }
    closeClient(fd)
    raise(Alarm(Alarm.IpcLineTooLong, socketFile, granted, peerPid))

  /** The one command of this connection. An empty line closes with no reply. */
  private def runLine(fd: CInt, text: String): Unit =
    val (socketFile, granted, peerPid) = clients(fd)
    pendingLines = pendingLines - fd
    lineArrivedOrGone(fd)
    if text.isEmpty then closeClient(fd)
    else
      val line = text.trim
      IpcGate.admit(granted, line) match
        case Left(reply) =>
          withZone { IpcSocket.writeLine(fd, toCString(IpcCodec.encodeEnvelope(Envelope(granted, reply)))) }
          closeClient(fd)
          reply match
            case Denied(command, required) =>
              raise(Alarm(Alarm.IpcDenied, socketFile, granted, peerPid, command = Some(command), required = Some(required)))
            case Err(message) =>
              raise(Alarm(Alarm.IpcParseError, socketFile, granted, peerPid,
                detail = Some(IpcAlarms.parseErrorDetail(message, line))))
            case _ => ()
        case Right(cmd) =>
          val (newState, dispatched, dispatchResp) =
            EventHandler.run(Server.config, Server.wm)(IpcDispatch.dispatch(cmd))
          Server.commitState(newState)
          // `reload-config`, `gamma-set` and `gamma-reset`
          // run their effect before the reply, so the reply is the outcome
          // (`Err` names the rejected file, or the output that did not take
          // the gamma); every other command replies first and runs its
          // effects after.
          val (effects, resp) = cmd match
            case ReloadConfigCmd =>
              val (reload, rest) = dispatched.partition(_ == ShellEffect.ReloadConfig)
              val reply = reload.headOption.fold(dispatchResp) { _ =>
                val (outcome, refused) = ConfigFile.reloadConfig(granted)
                // An overrides value of a Privileged-class key a Control reload refused.
                refused.foreach(key => raise(Alarm(Alarm.IpcDenied, socketFile, granted, peerPid,
                  command = Some("reload-config"), required = Some(Capability.Privileged),
                  detail = Some(s"overrides $key"))))
                ConfigReload.reply(outcome)
              }
              (rest, reply)
            case GammaSet(_) | GammaResetCmd =>
              val (gamma, rest) = dispatched.partition(_.isInstanceOf[ShellEffect.SetGamma])
              val reply = gamma.headOption.fold(dispatchResp) { effect =>
                Effects.executeEffect(effect)
                val failed = Server.gammaNotApplied
                Server.gammaNotApplied = Nil
                ConfigReload.gammaSetReply(failed)
              }
              (rest, reply)
            case _ => (dispatched, dispatchResp)
          val wrote = withZone { IpcSocket.writeLine(fd, toCString(IpcCodec.encodeEnvelope(Envelope(granted, resp)))) }
          // `subscribe` keeps the fd open and pushes frames from
          // statusChanged from here on; every other command closes same as
          // before. A failed first write means the client is already gone.
          cmd match
            case Subscribe if wrote == IpcSocket.WriteResult.Written => subscribers = subscribers + fd
            case _                                                   => closeClient(fd)
          effects.foreach(Effects.executeEffect)

  /** Write `resp` to every subscriber, each enveloped with its own tier.
    * A write that would block drops that frame: one
    * `[ipc] subscriber N lagging` line when the drop starts, not
    * one per dropped frame, and its source also polls for writable from then
    * on. One `[ipc] subscriber N caught up, M frames dropped` line
    * follows the write that ends the lag: a status frame that goes out whole,
    * here or in [[catchUp]]. An alarm frame that goes out whole does not end
    * the lag of a subscriber that dropped a status frame: its status is still
    * wrong. A short write cannot be resumed and closes the subscriber. Shared
    * by `statusChanged` and `raise` — alarm frames bypass `lastPublished`
    * (they are not status).
    */
  private def pushToSubscribers(resp: IpcResponse): Unit =
    if subscribers.nonEmpty then
      val isStatus = resp.isInstanceOf[StatusResponse]
      withZone {
        subscribers.foreach { fd =>
          writeFrame(fd, resp) match
            case IpcSocket.WriteResult.Written =>
              if isStatus || !droppedStatus.contains(fd) then endLag(fd)
            case IpcSocket.WriteResult.WouldBlock =>
              if !laggingCounts.contains(fd) then
                stdio.fprintf(stdio.stderr, c"[ipc] subscriber %d lagging\n", fd)
                WaylandEventLoop.fdUpdate(clientSources(fd), (WlEventReadable | WlEventWritable).toUInt)
              laggingCounts = laggingCounts + (fd -> (laggingCounts.getOrElse(fd, 0) + 1))
              if isStatus then droppedStatus = droppedStatus + fd
            case IpcSocket.WriteResult.ShortWrite =>
              closeClient(fd, partialFrame = true)
        }
      }

  private def writeFrame(fd: CInt, resp: IpcResponse)(using Zone): IpcSocket.WriteResult =
    IpcSocket.writeLine(fd, toCString(IpcCodec.encodeEnvelope(Envelope(clients(fd)._2, resp))))

  /** A lagging subscriber's socket is writable. One that dropped a
    * status frame gets the current status as one frame; one that dropped only
    * alarm frames gets no frame, and its lag ends here, as a mask left armed
    * on a writable socket would spin.
    */
  private def catchUp(fd: CInt): Unit =
    (if droppedStatus.contains(fd) then lastPublished else None) match
      case None => endLag(fd)
      case Some(status) =>
        withZone { writeFrame(fd, status) } match
          case IpcSocket.WriteResult.Written    => endLag(fd)
          case IpcSocket.WriteResult.WouldBlock => ()
          case IpcSocket.WriteResult.ShortWrite => closeClient(fd, partialFrame = true)

  private def endLag(fd: CInt): Unit =
    laggingCounts.get(fd).foreach { dropped =>
      stdio.fprintf(stdio.stderr, c"[ipc] subscriber %d caught up, %d frames dropped\n", fd, dropped)
      laggingCounts = laggingCounts - fd
      droppedStatus = droppedStatus - fd
      WaylandEventLoop.fdUpdate(clientSources(fd), WlEventReadable.toUInt)
    }

  /** Called after every `Server.wm` commit. Recomputes the status
    * frame and, only if it differs from the last one actually sent, writes it
    * to every subscriber — so a burst of events that leaves the status bar
    * unchanged (e.g. a workspace switch that also moves focus) emits exactly
    * one frame, not one per event.
    */
  def statusChanged(wm: CompositorState): Unit =
    statusCache.next(wm).foreach { current =>
      lastPublished = Some(current)
      pushToSubscribers(current)
    }

  /** ADR compositor-adr-0003 decision 4: one greppable log line
    * plus an `Alarm` frame to every subscriber, for a denial or any other
    * strange connection event. No rate limit, no dedup.
    */
  def raise(a: Alarm): Unit =
    Log.logLine(IpcAlarms.logLine(a))
    pushToSubscribers(a)
