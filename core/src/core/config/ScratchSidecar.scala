package core.config

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json

/**
 * Where the scratch slot's claimant pid comes from, pure side (shell:
 * `compositor/Scratch.scala`). `agentui.command` in `/etc/swc/config.json` is
 * spawned by the compositor, so the pid is known; `overrides.json` cannot set it
 * (`agentui` is [[ConfigOverrides.Foreign]], never layered: a command swc execs
 * is policy, as `agent`). Without it, `$XDG_RUNTIME_DIR/agentica/ui.pid`
 * (`agentica-ui --pid-file`) is read at map time, under [[pidFileProblem]].
 */
object ScratchSidecar:

  private val S_IFMT  = 0xf000 // 0o170000
  private val S_IFREG = 0x8000 // 0o100000

  /** More than any pid plus a newline: a longer file is not a pid file. */
  val MaxPidFileBytes = 32

  /** `agentui.command`: `None` when unset; a bad value is one warning and `None`. */
  def parseCommand(json: String): (Option[List[String]], List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          top.get(AgentUiConfig.Key) match
            case Some(Json.Obj(fields)) =>
              fields.get("command") match
                case None | Some(Json.Null) => (None, Nil)
                case Some(Json.Arr(items)) if items.nonEmpty && items.forall {
                    case Json.Str(s) => s.nonEmpty
                    case _           => false
                  } => (Some(items.collect { case Json.Str(s) => s }.toList), Nil)
                case Some(v) => (None, List(s"config: agentui.command ${Json.show(v)} is not a non-empty list of strings; ignored"))
            case _ => (None, Nil)
        case _ => (None, Nil)
    catch case NonFatal(_) => (None, Nil) // the other readers report invalid JSON

  /** `None` = no `XDG_RUNTIME_DIR`, no way to name the file. */
  def pidFilePath(runtimeDir: Option[String]): Option[String] =
    runtimeDir.filter(_.nonEmpty).map(d => s"$d/agentica/ui.pid")

  /**
   * Why a file with this `lstat` owner and mode is not trusted, or `None`: a
   * regular file (a symlink or a FIFO is not) owned by the compositor's uid
   * and not writable by group or others.
   */
  def pidFileProblem(path: String, fileUid: Int, mode: Int, procUid: Int): Option[String] =
    if (mode & S_IFMT) != S_IFREG then Some(s"$path is not a regular file")
    else ConfigOverrides.ownershipProblem(path, fileUid, mode, procUid)

  /** The pid in the file's text: one positive decimal integer. */
  def parsePid(text: String): Option[Int] =
    text.trim.toIntOption.filter(_ > 0).filter(_ => text.trim.forall(_.isDigit))
