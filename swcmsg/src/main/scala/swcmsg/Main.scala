package swcmsg

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{stdlib, stdio, string}
import scala.scalanative.unsigned.*
import scala.scalanative.posix.sys.socket.{
  socket, connect, AF_UNIX, SOCK_STREAM, sockaddr, socklen_t,
  setsockopt, SOL_SOCKET, SO_RCVTIMEO, SO_SNDTIMEO
}
import scala.scalanative.posix.sys.un.sockaddr_un
import scala.scalanative.posix.sys.unOps.*
import scala.scalanative.posix.sys.time.timeval
import scala.scalanative.posix.sys.timeOps.*
import scala.scalanative.posix.unistd.{read, write, close}
import scala.scalanative.posix.errno

/**
 * swcmsg — IPC client for the SWC Wayland compositor.
 *
 * Connects to one of the three tier sockets under XDG_RUNTIME_DIR (default
 * swc.sock, Privileged; `--socket` overrides), sends one JSON command,
 * prints the response, and exits by the parsed reply envelope: 0 for a
 * successful reply, 1 for an err/denied reply or one that fails to parse.
 */
object Main:

  private final val BUF_SIZE      = 4096
  private final val ReplyBufSize  = 65536

  /** The read loop below doubles a heap buffer from `ReplyBufSize`
    * up to this cap before giving up with `reply truncated`; `list-windows`
    * with many long titles (window title + app id per window) crosses the
    * fixed 64 KiB buffer this replaced. */
  private final val ReplyBufCap   = 16 * 1024 * 1024

  /** connect/write/read deadline: a compositor that never
    * answers must not hold the client for ever. */
  private final val DeadlineSeconds = 10

  private def setTimeout(fd: CInt, option: CInt)(using Zone): Unit =
    val tv = alloc[timeval]()
    tv.tv_sec = DeadlineSeconds
    tv.tv_usec = 0
    setsockopt(fd, SOL_SOCKET, option, tv.asInstanceOf[Ptr[Byte]], sizeof[timeval].toUInt)

  /** A `connect`/`write`/`read` that failed with `EAGAIN`/`EWOULDBLOCK` hit
    * `SO_SNDTIMEO`/`SO_RCVTIMEO`, not a real error or EOF. */
  private def isTimeoutErrno(): Boolean =
    errno.errno == errno.EAGAIN || errno.errno == errno.EWOULDBLOCK

  def main(args: Array[String]): Unit =
    if args.isEmpty then
      printUsage()
      stdlib.exit(1)

    var idx = 0
    var explicitSocket: Option[String] = None
    if args(0) == "--socket" then
      if args.length < 2 then
        printUsage()
        stdlib.exit(1)
      explicitSocket = Some(args(1))
      idx = 2

    if idx >= args.length then
      printUsage()
      stdlib.exit(1)

    val rest = args.drop(idx)

    if rest(0) == "subscribe" then
      subscribe(explicitSocket)
      return

    if rest(0) == "watch-config" then
      WatchConfig.run(rest.lift(1), explicitSocket, resolveSocketPath)
      return

    if rest(0) == "check-config" then
      CheckConfig.run(rest.lift(1), rest.lift(2))
      return

    val json = buildJson(rest)
    if json.isEmpty then
      printUsage()
      stdlib.exit(1)

    val z = Zone.open()
    given Zone = z

    val socketPath = resolveSocketPath(explicitSocket)

    val fd = socket(AF_UNIX, SOCK_STREAM, 0)
    if fd < 0 then
      stdio.fprintf(stdio.stderr, c"swcmsg: socket() failed\n")
      stdlib.exit(1)

    setTimeout(fd, SO_SNDTIMEO)
    setTimeout(fd, SO_RCVTIMEO)

    // Build sockaddr_un using posixlib type-safe struct
    val addr = alloc[sockaddr_un]()
    string.memset(addr.asInstanceOf[Ptr[Byte]], 0, sizeof[sockaddr_un].toUSize)
    addr.sun_family = AF_UNIX.toUShort
    string.strncpy(addr.sun_path.at(0), toCString(socketPath), 107.toUSize)

    if connect(fd, addr.asInstanceOf[Ptr[sockaddr]], sizeof[sockaddr_un].toUInt) < 0 then
      val timedOut = isTimeoutErrno()
      close(fd)
      if timedOut then
        stdio.fprintf(stdio.stderr, c"swcmsg: no reply from %s in 10 s\n", toCString(socketPath))
      else
        stdio.fprintf(stdio.stderr, c"swcmsg: cannot connect to %s\n", toCString(socketPath))
      stdlib.exit(1)

    // Send command + newline
    val line     = json + "\n"
    val lineCStr = toCString(line)
    val lineLen  = string.strlen(lineCStr)
    var sent: Long = 0L
    var writeTimedOut = false
    while sent < lineLen.toLong && !writeTimedOut do
      val r = write(fd, lineCStr.asInstanceOf[Ptr[Byte]] + sent.toInt, (lineLen.toLong - sent).toUSize)
      if r <= 0 then
        if isTimeoutErrno() then writeTimedOut = true
        else
          stdio.fprintf(stdio.stderr, c"swcmsg: write error\n")
          close(fd)
          stdlib.exit(1)
      else sent += r.toLong

    if writeTimedOut then
      close(fd)
      stdio.fprintf(stdio.stderr, c"swcmsg: no reply from %s in 10 s\n", toCString(socketPath))
      stdlib.exit(1)

    // Read response line. A heap buffer, not `stackalloc`: it grows by
    // doubling past `ReplyBufSize` up to `ReplyBufCap`, which a
    // fixed-size stack allocation cannot do.
    var capacity  = ReplyBufSize
    var buf       = stdlib.malloc(capacity.toUSize)
    string.memset(buf, 0, capacity.toUSize)
    var totalRead = 0
    var reading   = true
    var readTimedOut = false
    while reading && totalRead < capacity - 1 do
      val r = read(fd, buf + totalRead, (capacity - 1 - totalRead).toUSize)
      if r < 0 && isTimeoutErrno() then
        // EAGAIN from SO_RCVTIMEO is a deadline, not the EOF that `r <= 0`
        // otherwise means (the reply ended).
        reading = false
        readTimedOut = true
      else if r <= 0 then
        reading = false
      else
        var i = 0
        while i < r.toInt && reading do
          if !(buf + totalRead + i) == '\n'.toByte then
            !(buf + totalRead + i) = 0.toByte
            reading = false
          i += 1
        if reading then
          totalRead += r.toInt
          // Buffer full, newline not found yet, room left to grow: double
          // (capped at `ReplyBufCap`) so the outer `while` keeps reading
          // instead of falling out with `reading` still true.
          if totalRead >= capacity - 1 && capacity < ReplyBufCap then
            val newCapacity = math.min(capacity * 2, ReplyBufCap)
            val grown = stdlib.realloc(buf, newCapacity.toUSize)
            string.memset(grown + capacity, 0, (newCapacity - capacity).toUSize)
            buf = grown
            capacity = newCapacity

    close(fd)

    if readTimedOut then
      stdio.fprintf(stdio.stderr, c"swcmsg: no reply from %s in 10 s\n", toCString(socketPath))
      stdlib.exit(1)

    // `reading` is still true only if the loop ran out of buffer space
    // (at `ReplyBufCap`) without ever finding the terminating newline.
    if reading then
      stdio.fprintf(stdio.stderr, c"swcmsg: reply truncated\n")
      stdlib.exit(1)

    val response = fromCString(buf)
    stdio.fprintf(stdio.stdout, c"%s\n", buf)
    stdlib.free(buf)

    z.close()

    swc.ipc.IpcCodec.parseEnvelope(response) match
      case Right(swc.ipc.Envelope(_, _: swc.ipc.Err | _: swc.ipc.Denied)) => stdlib.exit(1)
      case Right(_)                                                      => ()
      case Left(_)                                                       => stdlib.exit(1)

  /** `value`'s socket file: `--socket`'s argument if given, else
    * `swc.ipc.Sockets.Privileged`. A value containing `/` is used as given;
    * otherwise it resolves under `$XDG_RUNTIME_DIR`. */
  private def resolveSocketPath(explicitSocket: Option[String]): String =
    val value = explicitSocket.getOrElse(swc.ipc.Sockets.Privileged)
    if value.contains("/") then value
    else
      val runtimeDirPtr = stdlib.getenv(c"XDG_RUNTIME_DIR")
      if runtimeDirPtr == null then
        stdio.fprintf(stdio.stderr, c"swcmsg: XDG_RUNTIME_DIR not set\n")
        stdlib.exit(1)
      s"${fromCString(runtimeDirPtr)}/$value"

  /** `subscribe`: send the command, then print every newline-delimited
    * `StatusResponse` frame as it arrives until the server closes the
    * connection (EOF). Each line is flushed immediately — stdout is
    * block-buffered once redirected to a file, and a panel (or a test
    * checking that file) needs the frame visible without waiting for swcmsg
    * to exit. */
  private def subscribe(explicitSocket: Option[String]): Unit =
    val z = Zone.open()
    given Zone = z

    val socketPath = resolveSocketPath(explicitSocket)

    val fd = socket(AF_UNIX, SOCK_STREAM, 0)
    if fd < 0 then
      stdio.fprintf(stdio.stderr, c"swcmsg: socket() failed\n")
      stdlib.exit(1)

    // SO_SNDTIMEO only: connect and the one-shot `subscribe` write get the
    // 10 s deadline; the frame read below stays open for ever
    // (a quiet status stream is correct).
    setTimeout(fd, SO_SNDTIMEO)

    val addr = alloc[sockaddr_un]()
    string.memset(addr.asInstanceOf[Ptr[Byte]], 0, sizeof[sockaddr_un].toUSize)
    addr.sun_family = AF_UNIX.toUShort
    string.strncpy(addr.sun_path.at(0), toCString(socketPath), 107.toUSize)

    if connect(fd, addr.asInstanceOf[Ptr[sockaddr]], sizeof[sockaddr_un].toUInt) < 0 then
      val timedOut = isTimeoutErrno()
      close(fd)
      if timedOut then
        stdio.fprintf(stdio.stderr, c"swcmsg: no reply from %s in 10 s\n", toCString(socketPath))
      else
        stdio.fprintf(stdio.stderr, c"swcmsg: cannot connect to %s\n", toCString(socketPath))
      stdlib.exit(1)

    val cmdCStr = toCString("""{"cmd":"subscribe"}""" + "\n")
    val cmdLen  = string.strlen(cmdCStr)
    var sent: Long = 0L
    var writeTimedOut = false
    while sent < cmdLen.toLong && !writeTimedOut do
      val r = write(fd, cmdCStr.asInstanceOf[Ptr[Byte]] + sent.toInt, (cmdLen.toLong - sent).toUSize)
      if r <= 0 then
        if isTimeoutErrno() then writeTimedOut = true
        else
          stdio.fprintf(stdio.stderr, c"swcmsg: write error\n")
          close(fd)
          stdlib.exit(1)
      else sent += r.toLong

    if writeTimedOut then
      close(fd)
      stdio.fprintf(stdio.stderr, c"swcmsg: no reply from %s in 10 s\n", toCString(socketPath))
      stdlib.exit(1)

    val buf = stackalloc[Byte](BUF_SIZE.toUSize)
    val c   = stackalloc[Byte]()
    var running = true
    while running do
      var n = 0
      var eof = false
      var sawNewline = false
      while !sawNewline && !eof && n < BUF_SIZE - 1 do
        val r = read(fd, c, 1.toUSize)
        if r <= 0 then eof = true
        else if !c == '\n'.toByte then sawNewline = true
        else
          !(buf + n) = !c
          n += 1
      if sawNewline then
        !(buf + n) = 0.toByte
        stdio.fprintf(stdio.stdout, c"%s\n", buf)
        stdio.fflush(stdio.stdout)
      if eof then running = false

    close(fd)
    z.close()

  private def buildJson(args: Array[String]): String =
    args(0) match
      case "list-windows"      => """{"cmd":"list-windows"}"""
      case "get-focused"       => """{"cmd":"get-focused"}"""
      case "close-focused"     => """{"cmd":"close-focused"}"""
      case "exit"              => """{"cmd":"exit"}"""
      case "get-status"        => """{"cmd":"get-status"}"""
      case "list-outputs"      => """{"cmd":"list-outputs"}"""
      case "get-focused-output" => """{"cmd":"get-focused-output"}"""
      case "spawn" =>
        if args.length < 2 then ""
        else
          val spawnArgs = args.drop(1).map(a => s""""$a"""").mkString("[", ",", "]")
          s"""{"cmd":"spawn","args":$spawnArgs}"""
      case "focus-output" =>
        if args.length < 2 then ""
        else s"""{"cmd":"focus-output","index":${args(1)}}"""
      case "move-to-output" =>
        if args.length < 2 then ""
        else s"""{"cmd":"move-to-output","index":${args(1)}}"""
      case "switch-workspace" =>
        if args.length < 2 then ""
        else s"""{"cmd":"switch-workspace","workspace":${args(1)}}"""
      case "move-to-workspace" =>
        if args.length < 2 then ""
        else s"""{"cmd":"move-to-workspace","workspace":${args(1)}}"""
      case "layout" =>
        if args.length < 3 then ""
        else args(1) match
          case "set-master-ratio" =>
            s"""{"cmd":"layout-set-master-ratio","value":${args(2)}}"""
          case "set-master-count" =>
            s"""{"cmd":"layout-set-master-count","value":${args(2)}}"""
          case _ => ""
      case "gamma" =>
        if args.length < 2 then ""
        else args(1) match
          case "reset" => """{"cmd":"gamma-reset"}"""
          case "set" =>
            if args.length < 3 then ""
            else s"""{"cmd":"gamma-set","value":${args(2)}}"""
          case _ => ""
      case "set-idle-timeout" =>
        if args.length < 2 then ""
        else s"""{"cmd":"set-idle-timeout","seconds":${args(1)}}"""
      case "set-screen-off-timeout" =>
        if args.length < 2 then ""
        else s"""{"cmd":"set-screen-off-timeout","seconds":${args(1)}}"""
      case "screen-cycle" =>
        if args.length < 2 then """{"cmd":"screen-cycle"}"""
        else s"""{"cmd":"screen-cycle","seconds":${args(1)}}"""
      case "reload-config"     => """{"cmd":"reload-config"}"""
      case "agent-toggle"      => swc.ipc.IpcCodec.encodeCommand(swc.ipc.AgentToggle)
      // The text is free-form, so through the codec (JSON escaping)
      case "chat" =>
        if args.length < 2 then ""
        else swc.ipc.IpcCodec.encodeCommand(swc.ipc.Chat(args.drop(1).mkString(" ")))
      case _ => ""

  private def printUsage(): Unit =
    stdio.fprintf(stdio.stderr, c"Usage: swcmsg [--socket <file|path>] <command> [args]\n")
    stdio.fprintf(stdio.stderr, c"Commands:\n")
    stdio.fprintf(stdio.stderr, c"  list-windows\n")
    stdio.fprintf(stdio.stderr, c"  get-focused\n")
    stdio.fprintf(stdio.stderr, c"  close-focused\n")
    stdio.fprintf(stdio.stderr, c"  exit\n")
    stdio.fprintf(stdio.stderr, c"  spawn <program> [args...]\n")
    stdio.fprintf(stdio.stderr, c"  get-status\n")
    stdio.fprintf(stdio.stderr, c"  subscribe   (keep the connection open, print a frame on every change)\n")
    stdio.fprintf(stdio.stderr, c"  list-outputs\n")
    stdio.fprintf(stdio.stderr, c"  get-focused-output\n")
    stdio.fprintf(stdio.stderr, c"  focus-output <index>\n")
    stdio.fprintf(stdio.stderr, c"  move-to-output <index>\n")
    stdio.fprintf(stdio.stderr, c"  switch-workspace <1-9>\n")
    stdio.fprintf(stdio.stderr, c"  move-to-workspace <1-9>\n")
    stdio.fprintf(stdio.stderr, c"  layout set-master-ratio <ratio>\n")
    stdio.fprintf(stdio.stderr, c"  layout set-master-count <count>\n")
    stdio.fprintf(stdio.stderr, c"  gamma set <0.1-1.0>\n")
    stdio.fprintf(stdio.stderr, c"  gamma reset\n")
    stdio.fprintf(stdio.stderr, c"  set-idle-timeout <seconds>   (0 disables)\n")
    stdio.fprintf(stdio.stderr, c"  set-screen-off-timeout <seconds>   (0 disables)\n")
    stdio.fprintf(stdio.stderr, c"  screen-cycle [seconds]\n")
    stdio.fprintf(stdio.stderr, c"  reload-config\n")
    stdio.fprintf(stdio.stderr, c"  watch-config [path]   (send reload-config on every write of overrides.json; default $$SWC_OVERRIDES, else $$XDG_CONFIG_HOME/swc/overrides.json)\n")
    stdio.fprintf(stdio.stderr, c"  check-config [system-path] [overrides-path]   (run reload-config's validator offline, no compositor needed; defaults /etc/swc/config.json and $$SWC_OVERRIDES, else $$XDG_CONFIG_HOME/swc/overrides.json)\n")
    stdio.fprintf(stdio.stderr, c"  chat <text...>   (open the agent chat and submit)\n")
    stdio.fprintf(stdio.stderr, c"  agent-toggle   (swap the agent view in or out, as Super+A; get-status reports agent: shown | hidden | absent)\n")
    stdio.fprintf(stdio.stderr, c"Socket: <XDG_RUNTIME_DIR>/swc.sock (Privileged) unless --socket; swc-ctl.sock = Control, swc-ro.sock = Observe\n")
