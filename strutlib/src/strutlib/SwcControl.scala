package strutlib

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.string
import scala.scalanative.posix.sys.socket.{socket, connect, AF_UNIX, SOCK_STREAM, sockaddr}
import scala.scalanative.posix.sys.un.sockaddr_un
import scala.scalanative.posix.sys.unOps.*
import scala.scalanative.posix.unistd.{read, close}

import swc.ipc.{Denied, Err, IpcCodec, IpcResponse, SwitchWorkspaceCmd}
import strutlib.ffi.Strut.strut_wait_readable

/**
 * One-shot swc IPC commands from the panel (a click on a
 * workspace cell sends `switch-workspace`). Its own connection per command,
 * separate from [[SwcStatusSource]]'s subscription, which carries frames
 * only. The command is `Control`-tier (ipc-authorization §5): the caller
 * passes the Control-tier socket, never the privileged one, and this is the
 * only command strut sends besides `subscribe` — never one forwarded from a
 * widget or plugin (ADR compositor-adr-0003 decision 8).
 * Replies are tier envelopes; `denied` and `err` are a `Left`.
 */
object SwcControl:

  private val ReplyTimeoutMs = 1000
  private val BufSize        = 4096
  private val MsgNoSignal    = 0x4000

  /** Send `switch-workspace n`, wait up to [[ReplyTimeoutMs]] for the reply line; `Left` says why it failed. */
  def switchWorkspace(socketPath: String, n: Int): Either[String, IpcResponse] =
    val fd = socket(AF_UNIX, SOCK_STREAM, 0)
    if fd < 0 then Left("socket(2) failed")
    else
      try
        Zone:
          val addr = alloc[sockaddr_un]()
          string.memset(addr.asInstanceOf[Ptr[Byte]], 0, sizeof[sockaddr_un])
          addr.sun_family = AF_UNIX.toUShort
          string.strncpy(addr.sun_path.at(0), toCString(socketPath), 107.toUSize)
          if connect(fd, addr.asInstanceOf[Ptr[sockaddr]], sizeof[sockaddr_un].toUInt) != 0 then
            Left(s"cannot connect to $socketPath")
          else
            val line = toCString(IpcCodec.encodeCommand(SwitchWorkspaceCmd(n)) + "\n")
            val len  = string.strlen(line).toLong
            var sent = 0L
            while sent < len && sent >= 0 do
              val r = scala.scalanative.posix.sys.socket
                .send(fd, (line + sent).asInstanceOf[Ptr[Byte]], (len - sent).toUSize, MsgNoSignal).toLong
              sent = if r <= 0 then -1L else sent + r
            if sent != len then Left("send failed")
            else readReply(fd).flatMap(IpcCodec.parseEnvelope).flatMap { e =>
              e.response match
                case Err(msg)              => Left(msg)
                case Denied(cmd, required) => Left(s"denied $cmd (requires ${required.wireName}, tier=${e.tier.wireName})")
                case ok                    => Right(ok)
            }
      finally close(fd)

  private def readReply(fd: CInt): Either[String, String] =
    val buf = stackalloc[Byte](BufSize)
    val sb  = new StringBuilder
    var done: Option[Either[String, String]] = None
    while done.isEmpty do
      if strut_wait_readable(fd, ReplyTimeoutMs) <= 0 then done = Some(Left("no reply"))
      else
        val n = read(fd, buf, BufSize.toUSize).toInt
        if n <= 0 then done = Some(if sb.nonEmpty then Right(sb.toString) else Left("closed without a reply"))
        else
          var i = 0
          while i < n do
            sb.append((buf(i) & 0xff).toChar)
            i += 1
          val nl = sb.indexOf('\n')
          if nl >= 0 then done = Some(Right(sb.substring(0, nl)))
    done.get
