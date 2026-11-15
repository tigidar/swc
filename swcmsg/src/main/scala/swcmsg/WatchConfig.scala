package swcmsg

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{stdlib, stdio, string, signal as libcSignal}
import scala.scalanative.unsigned.*
import scala.scalanative.posix.sys.socket.{
  socket, connect, AF_UNIX, SOCK_STREAM, sockaddr,
  setsockopt, SOL_SOCKET, SO_RCVTIMEO, SO_SNDTIMEO
}
import scala.scalanative.posix.sys.un.sockaddr_un
import scala.scalanative.posix.sys.unOps.*
import scala.scalanative.posix.sys.stat.mkdir
import scala.scalanative.posix.sys.time.timeval
import scala.scalanative.posix.sys.timeOps.*
import scala.scalanative.posix.unistd.{read, write, close, _exit}
import scala.scalanative.posix.{errno, signal as posixSignal}

import core.config.{ConfigOverrides, ConfigWatch, Debounce}

/** inotify(7) and poll(2): libc, no new dependency. */
@extern
private object WatchFfi:
  def inotify_init1(flags: CInt): CInt = extern
  def inotify_add_watch(fd: CInt, path: CString, mask: CUnsignedInt): CInt = extern
  def poll(fds: Ptr[CStruct3[CInt, CShort, CShort]], nfds: CSize, timeout: CInt): CInt = extern

/**
 * `swcmsg watch-config [path]` (design runtime-config-control-plane
 * Option B2): watch `overrides.json` through an inotify watch on its parent
 * directory and send `{"cmd":"reload-config"}` once per burst of completed
 * writes (`core.config.Debounce`), so a widget's write applies live without
 * the compositor watching files. The reload does the owner/mode trust check;
 * the watcher does not. Runs until SIGTERM / SIGINT, which exit 0.
 */
object WatchConfig:

  private final val InCloexec   = 0x80000
  private final val PollIn      = 0x1.toShort
  private final val EventBuf    = 4096
  private final val HeaderBytes = 16 // struct inotify_event: wd, mask, cookie, len; then name[len]
  private final val RetryMs     = 1000
  private final val ReplyBufSize = 65536

  /** connect/write/read deadline on the one-shot `reload-config` round trip:
    * a compositor that never answers must not hold this watcher
    * for ever. */
  private final val DeadlineSeconds = 10

  private val onTerm: CFuncPtr1[CInt, Unit] = (_: CInt) => _exit(0)

  private def setTimeout(fd: CInt, option: CInt)(using Zone): Unit =
    val tv = alloc[timeval]()
    tv.tv_sec = DeadlineSeconds
    tv.tv_usec = 0
    setsockopt(fd, SOL_SOCKET, option, tv.asInstanceOf[Ptr[Byte]], sizeof[timeval].toUInt)

  /** A `connect`/`write`/`read` that failed with `EAGAIN`/`EWOULDBLOCK` hit
    * `SO_SNDTIMEO`/`SO_RCVTIMEO`, not a real error or EOF. */
  private def isTimeoutErrno(): Boolean =
    errno.errno == errno.EAGAIN || errno.errno == errno.EWOULDBLOCK

  def run(explicitPath: Option[String], explicitSocket: Option[String], socketPath: Option[String] => String): Unit =
    val path = explicitPath.orElse(ConfigOverrides.path(env("SWC_OVERRIDES"), env("XDG_CONFIG_HOME"), env("HOME"))) match
      case Some(p) => p
      case None =>
        stdio.fprintf(stdio.stderr, c"swcmsg: watch-config: no path (SWC_OVERRIDES, XDG_CONFIG_HOME and HOME unset)\n")
        stdlib.exit(1)
        ""
    val dir  = ConfigWatch.parent(path)
    val sock = socketPath(explicitSocket)

    libcSignal.signal(posixSignal.SIGTERM, onTerm)
    libcSignal.signal(posixSignal.SIGINT, onTerm)
    libcSignal.signal(posixSignal.SIGPIPE, libcSignal.SIG_IGN)

    val ifd = WatchFfi.inotify_init1(InCloexec)
    if ifd < 0 then
      say(s"swcmsg: watch-config: inotify_init1 failed (errno ${errno.errno})")
      stdlib.exit(1)

    val pfd = stackalloc[CStruct3[CInt, CShort, CShort]]()
    pfd._1 = ifd
    pfd._2 = PollIn
    val buf = stackalloc[Byte](EventBuf.toUSize)

    var watching = addWatch(ifd, dir)
    say(s"swcmsg: watch-config: watching $path${if watching then "" else s" ($dir not watchable yet; retrying)"}")
    var debounce = Debounce(ConfigWatch.DefaultWindowMs)

    while true do
      val timeout =
        val t = debounce.timeoutMs(nowMs())
        if watching then t else if t < 0 then RetryMs else math.min(t, RetryMs)
      pfd._3 = 0.toShort
      val n = WatchFfi.poll(pfd, 1.toUSize, timeout)
      if n > 0 && (pfd._3 & PollIn) != 0 then
        val r = read(ifd, buf, EventBuf.toUSize).toInt
        var off = 0
        while off + HeaderBytes <= r do
          val mask = !(buf + off + 4).asInstanceOf[Ptr[CInt]]
          val len  = (!(buf + off + 12).asInstanceOf[Ptr[CInt]])
          val name = if len > 0 then fromCString(buf + off + HeaderBytes) else ""
          if ConfigWatch.relevant(name, mask, path) then debounce = debounce.onEvent(nowMs())
          if len == 0 && ConfigWatch.watchLost(mask) then
            if watching then say(s"swcmsg: watch-config: lost the watch on $dir; retrying")
            watching = false
          off += HeaderBytes + len
      if !watching then
        watching = addWatch(ifd, dir)
        // The directory came back: the file may have changed meanwhile.
        if watching then
          say(s"swcmsg: watch-config: watching $path again")
          debounce = debounce.onEvent(nowMs() - ConfigWatch.DefaultWindowMs)
      if debounce.due(nowMs()) then
        debounce = debounce.fired
        say(s"swcmsg: watch-config: $path changed; reload-config ${reload(sock)}")

  /** Watch `dir`, creating it (and its parents) first: the file may not exist yet. */
  private def addWatch(ifd: Int, dir: String): Boolean =
    Zone.acquire { implicit z =>
      mkdirs(dir)
      WatchFfi.inotify_add_watch(ifd, toCString(dir), ConfigWatch.WatchMask.toUInt) >= 0
    }

  private def mkdirs(dir: String)(using Zone): Unit =
    val parts = dir.split('/').filter(_.nonEmpty)
    var acc = if dir.startsWith("/") then "" else "."
    for p <- parts do
      acc = s"$acc/$p"
      mkdir(toCString(acc), Integer.parseInt("755", 8).toUInt)
      ()

  /** One `reload-config` round trip: `ok`, or `error <why>`. */
  private def reload(socketPath: String): String =
    Zone.acquire { implicit z =>
      val fd = socket(AF_UNIX, SOCK_STREAM, 0)
      if fd < 0 then "error socket() failed"
      else
        setTimeout(fd, SO_SNDTIMEO)
        setTimeout(fd, SO_RCVTIMEO)
        val addr = alloc[sockaddr_un]()
        addr.sun_family = AF_UNIX.toUShort
        string.strncpy(addr.sun_path.at(0), toCString(socketPath), 107.toUSize)
        if connect(fd, addr.asInstanceOf[Ptr[sockaddr]], sizeof[sockaddr_un].toUInt) < 0 then
          val timedOut = isTimeoutErrno()
          close(fd)
          if timedOut then s"error no reply from $socketPath in $DeadlineSeconds s"
          else s"error cannot connect to $socketPath"
        else
          val line = toCString("""{"cmd":"reload-config"}""" + "\n")
          val len  = string.strlen(line).toInt
          var sent = 0
          var ok   = true
          var writeTimedOut = false
          while ok && sent < len do
            val w = write(fd, line + sent, (len - sent).toUSize).toInt
            if w <= 0 then
              if isTimeoutErrno() then writeTimedOut = true
              ok = false
            else sent += w
          if writeTimedOut then
            close(fd)
            s"error no reply from $socketPath in $DeadlineSeconds s"
          else if !ok then
            close(fd)
            "error write failed"
          else
            val reply = alloc[Byte](ReplyBufSize.toUSize)
            var got = 0
            var done = false
            var readTimedOut = false
            while !done && got < ReplyBufSize - 1 do
              val r = read(fd, reply + got, (ReplyBufSize - 1 - got).toUSize).toInt
              if r < 0 && isTimeoutErrno() then
                readTimedOut = true
                done = true
              else if r <= 0 then done = true
              else
                got += r
                if string.memchr(reply, '\n'.toInt, got.toUSize) != null then done = true
            close(fd)
            if readTimedOut then
              s"error no reply from $socketPath in $DeadlineSeconds s"
            else
              val text = new String(Array.tabulate(got)(i => reply(i)), "UTF-8").takeWhile(_ != '\n')
              swc.ipc.IpcCodec.parseEnvelope(text) match
                case Right(swc.ipc.Envelope(_, swc.ipc.Err(msg)))            => s"error $msg"
                case Right(swc.ipc.Envelope(_, swc.ipc.Denied(cmd, req)))     => s"error denied $cmd (requires ${req.wireName})"
                case Right(_)                                                => "ok"
                case Left(_) if text.isEmpty                                 => "error no reply"
                case Left(e)                                                 => s"error unparsable reply: ${e.toString.linesIterator.nextOption().getOrElse("")}"
    }

  private def env(name: String): Option[String] =
    Zone.acquire { implicit z =>
      val p = stdlib.getenv(toCString(name))
      if p == null then None else Some(fromCString(p))
    }

  private def nowMs(): Long = System.nanoTime() / 1000000L

  /** One line on stdout, flushed: under systemd stdout is a pipe to the journal. */
  private def say(line: String): Unit =
    Zone.acquire { implicit z =>
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
      stdio.fflush(stdio.stdout)
    }
