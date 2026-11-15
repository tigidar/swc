package core.ipc

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json
import swc.ipc.{Capability, Sockets}

/**
 * ADR compositor-adr-0003 decision 6: the `ipcSockets` key of
 * `/etc/swc/config.json` — which sockets exist and at what tier is
 * configuration, and a configuration can make `spawn` unreachable at every
 * entry point.
 */
object IpcSocketsConfig:

  private val knownFiles: Set[String] = Sockets.defaults.map(_._1).toSet

  /**
   * What an `ipcSockets` (or a whole file) that cannot be read
   * grants — the narrowest reading of an unknown intent: no Privileged
   * socket, so `spawn` is unreachable, and the two lower tiers as they are.
   */
  private val unreadable: List[(String, Capability)] =
    Sockets.defaults.filter(_._2 != Capability.Privileged)

  /**
   * The sockets to create, in `Sockets.defaults` order, `off` ones dropped,
   * plus one warning per unreadable value or unknown key. Never throws.
   * A missing `ipcSockets` key is `Sockets.defaults` and not a warning.
   * A value that cannot be read never widens: an entry that is
   * not `privileged|control|observe|off` turns that socket off, and an
   * `ipcSockets` that is not an object, invalid JSON or a non-object top
   * level turn `swc.sock` off — each with one warning.
   *
   * The invalid-JSON and top-level warnings here are the text every other
   * section reader gives (`…; ignored`), so `ConfigReload` still reports a
   * broken file once; [[atStartUp]] names the socket in those two lines.
   */
  def parse(json: String): (List[(String, Capability)], List[String]) = read(json, "ignored")

  /**
   * The start-up grant, from the system file alone as `ConfigOverrides.Read.text`
   * gives it (`ipcSockets` is system-only, so the overrides file has no say —
   * and a system file the overlay replaced with `{}` must not read as "no
   * `ipcSockets` key"). No file is `Sockets.defaults`; a file that exists and
   * cannot be read, or is not a JSON object, is `swc.sock` off, the warning
   * ending `; swc.sock off`; otherwise [[parse]].
   */
  def atStartUp(system: Option[Either[String, String]]): (List[(String, Capability)], List[String]) =
    system match
      case None             => (Sockets.defaults, Nil)
      case Some(Left(why))  => (unreadable, List(s"config: $why; swc.sock off"))
      case Some(Right(text)) => read(text, "swc.sock off")

  private def read(json: String, unreadableFile: String): (List[(String, Capability)], List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          top.get("ipcSockets") match
            case None | Some(Json.Null) => (Sockets.defaults, Nil)
            case Some(Json.Obj(fields)) =>
              val warnings = List.newBuilder[String]
              fields.keySet.diff(knownFiles).foreach { key =>
                warnings += s"config: ipcSockets.$key is not a known socket; ignored"
              }
              val grants = Sockets.defaults.flatMap { case (file, default) =>
                fields.get(file) match
                  case None => Some(file -> default)
                  case Some(Json.Str("off")) => None
                  case Some(j @ Json.Str(s)) =>
                    Capability.fromWire(s) match
                      case Some(cap) => Some(file -> cap)
                      case None =>
                        warnings += s"config: ipcSockets.$file ${Json.show(j)} is not privileged|control|observe|off; socket off"
                        None
                  case Some(j) =>
                    warnings += s"config: ipcSockets.$file ${Json.show(j)} is not privileged|control|observe|off; socket off"
                    None
              }
              (grants, warnings.result())
            case Some(other) => (unreadable, List(s"config: ipcSockets ${Json.show(other)} is not an object; swc.sock off"))
        case _ => (unreadable, List(s"config: top level is not an object; $unreadableFile"))
    catch case NonFatal(e) => (unreadable, List(s"config: invalid JSON (${e.getMessage}); $unreadableFile"))
