package core.chat

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json

/**
 * The agent child the compositor supervises over pipes (the shell
 * side is `compositor/AgentSupervisor.scala`). `command` is exec'd with
 * `env` added to the compositor's environment; stdin carries
 * [[core.ipc.AgentRequest]] lines, stdout [[core.ipc.ChatEvent]] lines.
 *
 * With `socket` set the same lines go over a connected `AF_UNIX`
 * stream to the agentica harness (a socket-activated user unit), and
 * `command` / `env` are not used: the compositor is no longer the ancestor of
 * a key-holding process. `wipeCommand` is what session end runs then
 * (`ChatHandler.wipeCredentials`).
 */
final case class AgentConfig(
    command: List[String],
    env: List[(String, String)] = Nil,
    socket: Option[String] = None,
    wipeCommand: List[String] = AgentConfig.DefaultWipeCommand):

  /** The config log line's tail: where the agent is reached. */
  def describe: String = socket.fold(command.mkString(" "))(p => s"socket $p")

object AgentConfig:

  val DefaultWipeCommand: List[String] = List("agentica-cred", "rm", "--all")

  /** `sockaddr_un.sun_path` holds 108 bytes, the terminating NUL included. */
  val MaxSocketPath = 107

  /** `$XDG_RUNTIME_DIR/agentica/agent.sock`: the harness unit's `ListenStream=%t/agentica/agent.sock`. */
  def defaultSocket(runtimeDir: Option[String]): Option[String] =
    runtimeDir.filter(_.nonEmpty).map(d => s"$d/agentica/agent.sock")

  private def strings(v: Json): Option[List[String]] = v match
    case Json.Arr(items) if items.nonEmpty && items.forall {
        case Json.Str(s) => s.nonEmpty
        case _           => false
      } => Some(items.collect { case Json.Str(s) => s }.toList)
    case _ => None

  /**
   * The top-level `agent` key of the desktop config JSON:
   * `{"socket": "/path", "command": ["prog", "arg"…], "env": {"K": "V"…},
   * "wipeCommand": ["prog", "arg"…]}`. Missing (or null) is `None` without a
   * warning: `AgentQuery` keeps the echo backend. `socket` wins over
   * `command`; with neither, `socket` defaults to [[defaultSocket]]. A
   * malformed value is `None` plus one warning per bad field. Never throws.
   */
  def parse(json: String, runtimeDir: Option[String] = None): (Option[AgentConfig], List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          top.get("agent") match
            case None | Some(Json.Null) => (None, Nil)
            case Some(Json.Obj(fields)) =>
              val command = fields.get("command") match
                case None | Some(Json.Null) => Right(Nil)
                case Some(v) => strings(v).toRight(s"config: agent.command ${Json.show(v)} is not a non-empty list of strings; agent off")
              val socket = fields.get("socket") match
                case None | Some(Json.Null) =>
                  if command.fold(_ => true, _.nonEmpty) then Right(None)
                  else defaultSocket(runtimeDir).map(Some(_))
                    .toRight("config: agent has neither command nor socket and XDG_RUNTIME_DIR is unset; agent off")
                case Some(Json.Str(p)) if p.startsWith("/") => Right(Some(p))
                case Some(other) => Left(s"config: agent.socket ${Json.show(other)} is not an absolute path; agent off")
              // The default too: a long XDG_RUNTIME_DIR would not fit sun_path.
              val socketChecked = socket.flatMap {
                case Some(p) if p.getBytes("UTF-8").length > MaxSocketPath =>
                  Left(s"config: agent.socket $p is longer than $MaxSocketPath bytes; agent off")
                case ok => Right(ok)
              }
              val env = fields.get("env") match
                case None | Some(Json.Null) => Right(Nil)
                case Some(Json.Obj(kv)) if kv.forall((k, v) => k.nonEmpty && !k.contains('=') && v.isInstanceOf[Json.Str]) =>
                  Right(kv.toList.sortBy(_._1).collect { case (k, Json.Str(v)) => k -> v })
                case Some(other) => Left(s"config: agent.env ${Json.show(other)} is not an object of strings; agent off")
              val wipe = fields.get("wipeCommand") match
                case None | Some(Json.Null) => Right(DefaultWipeCommand)
                case Some(v) => strings(v).toRight(s"config: agent.wipeCommand ${Json.show(v)} is not a non-empty list of strings; agent off")
              (command, socketChecked, env, wipe) match
                case (Right(c), Right(s), Right(e), Right(w)) => (Some(AgentConfig(c, e, s, w)), Nil)
                case _ => (None, List(command, socketChecked, env, wipe).collect { case Left(w) => w })
            case Some(other) => (None, List(s"config: agent ${Json.show(other)} is not an object; agent off"))
        case _ => (None, List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (None, List(s"config: invalid JSON (${e.getMessage}); ignored"))

/**
 * The respawn back-off. The first spawn is free; every spawn after
 * the agent exited is a restart, and at most [[Max]] restarts fit in any
 * [[WindowMs]]. A refused restart sets `limited`, which holds — whatever the
 * clock says — until [[reset]] (the overlay was closed).
 */
final case class AgentRestarts(times: Vector[Long] = Vector.empty, limited: Boolean = false):

  /** May the agent be restarted at `nowMs` (monotonic)? The new state counts it if so. */
  def attempt(nowMs: Long): (Boolean, AgentRestarts) =
    val recent = times.filter(t => nowMs - t < AgentRestarts.WindowMs)
    if limited || recent.length >= AgentRestarts.Max then (false, AgentRestarts(recent, limited = true))
    else (true, AgentRestarts(recent :+ nowMs, limited = false))

  def reset: AgentRestarts = AgentRestarts()

object AgentRestarts:
  val Max      = 3
  val WindowMs = 60000L

  val LimitMessage = "agent restart limit"

object AgentExit:

  /**
   * The transcript line for a reaped child, from its raw `waitpid` status:
   * a normal exit shows its code, a signal death the shell's `128 + signal`
   * (`kill -9` → `status 137`).
   */
  def message(waitStatus: Int): String =
    val sig = waitStatus & 0x7f
    val code = if sig == 0 then (waitStatus >> 8) & 0xff else 128 + sig
    s"agent exited (status $code)"

/**
 * The agent's stdout split into lines. Bytes, not chars: a read
 * may end inside a UTF-8 sequence. A line longer than [[MaxLine]] bytes is
 * cut there and the cut piece returned as its own (undecodable) line, so a
 * runaway child cannot grow the buffer without bound.
 */
final case class AgentLines(partial: Vector[Byte] = Vector.empty):

  def feed(chunk: Array[Byte]): (Vector[String], AgentLines) =
    val lines = Vector.newBuilder[String]
    var buf = partial
    chunk.foreach { b =>
      if b == '\n'.toByte then
        lines += new String(buf.toArray, "UTF-8")
        buf = Vector.empty
      else
        buf = buf :+ b
        if buf.length >= AgentLines.MaxLine then
          lines += new String(buf.toArray, "UTF-8")
          buf = Vector.empty
    }
    (lines.result().filter(_.trim.nonEmpty), AgentLines(buf))

object AgentLines:
  val MaxLine = 1 << 20
