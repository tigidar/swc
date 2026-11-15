package core.config

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json

/**
 * The per-user `overrides.json` laid over `/etc/swc/config.json`.
 *
 * `overrides.json` is the settings widget's fast-write channel
 * (`nix/modules/desktop-config.nix`): user-writable, so only the
 * [[Overridable]] top-level keys may come from it. Grant and policy keys
 * ([[SystemOnly]]: `ipcSockets`, ADR compositor-adr-0003 decision 6) are taken
 * from `/etc/swc/config.json` alone; [[Foreign]] keys belong to another reader
 * (strut; the agentica window) and are dropped without a warning. Every other key in
 * the overrides file is ignored with one warning.
 *
 * swc never writes `overrides.json`. A writer keeps the keys it does not own
 * (`strut`) by writing `JsonOverlay.deep(file, change)`, never `change` alone.
 */
object ConfigOverrides:

  /** The user's own desktop settings: the `settings` tree of `desktop-config.nix`. */
  val Overridable: Set[String] = Set(
    "outputs", "keyboard", "pointer", "touchpad", "cursor", "idle", "gamma",
    "layout", "terminal", "startupScreenCycle", "screenCycleOffSeconds", "decorations", "focus",
    "windowRules")

  /**
   * Grants and policy: `/etc/swc/config.json` only. `agent` is
   * the command swc execs and will hand a tier fd (the `ipc-authorization`
   * work), so it is policy, not a user setting.
   */
  val SystemOnly: Set[String] = Set("ipcSockets", "agent")

  /**
   * Another program's section of the same file; no swc reader looks at it.
   * `agentui` is the agentica window's ([[AgentUiConfig]]), cut to
   * its own allowlist by that reader.
   */
  val Foreign: Set[String] = Set("strut", AgentUiConfig.Key)

  /** Every top-level key a decision has been made for. */
  val Classified: Set[String] = Overridable ++ SystemOnly ++ Foreign

  /** `$SWC_OVERRIDES`, else `$XDG_CONFIG_HOME/swc/overrides.json`, else `$HOME/.config/swc/overrides.json`. */
  def path(swcOverrides: Option[String], xdgConfigHome: Option[String], home: Option[String]): Option[String] =
    swcOverrides.filter(_.nonEmpty)
      .orElse(xdgConfigHome.filter(_.nonEmpty).map(d => s"$d/swc/overrides.json"))
      .orElse(home.filter(_.nonEmpty).map(h => s"$h/.config/swc/overrides.json"))

  private val GroupOrOtherWrite = 0x12 // S_IWGRP | S_IWOTH (0o022)

  /**
   * Why an overrides file with this owner and mode is not trusted, or `None`:
   * it must be owned by the compositor's uid and not writable by group or
   * others.
   */
  def ownershipProblem(path: String, fileUid: Int, mode: Int, procUid: Int): Option[String] =
    val octal = Integer.toOctalString(mode & 0xfff)
    if fileUid != procUid then Some(s"$path is owned by uid $fileUid, not $procUid")
    else if (mode & GroupOrOtherWrite) != 0 then Some(s"$path is writable by group or others (mode 0$octal)")
    else None

  private val FileTypeMask    = 0xf000 // S_IFMT
  private val RegularFileType = 0x8000 // S_IFREG
  private val DirectoryType   = 0x4000 // S_IFDIR
  private val FifoType        = 0x1000 // S_IFIFO
  private val CharDeviceType  = 0x2000 // S_IFCHR
  private val BlockDeviceType = 0x6000 // S_IFBLK
  private val SocketType      = 0xc000 // S_IFSOCK

  /** A config file larger than this has no valid meaning either. */
  val MaxFileSize: Long = 1024L * 1024L // 1 MiB

  /**
   * Why a file at `path` with this `st_mode` and `st_size` has no
   * valid meaning as a config file, or `None`. A FIFO, directory, device or
   * socket passes the ownership and permission bits unchanged (`mode`'s type
   * bits are orthogonal to its permission bits), but opening it for read
   * waits for a writer and blocks the wl event loop — `stat` already follows
   * a symlink, so a link to one of these is refused the same way. A file
   * above [[MaxFileSize]] is the slower form of the same stall.
   */
  def fileProblem(path: String, mode: Int, size: Long): Option[String] =
    (mode & FileTypeMask) match
      case RegularFileType =>
        if size > MaxFileSize then Some(s"$path is $size bytes, over the $MaxFileSize byte limit") else None
      case DirectoryType   => Some(s"$path is a directory, not a regular file")
      case FifoType        => Some(s"$path is a FIFO, not a regular file")
      case CharDeviceType  => Some(s"$path is a character device, not a regular file")
      case BlockDeviceType => Some(s"$path is a block device, not a regular file")
      case SocketType      => Some(s"$path is a socket, not a regular file")
      case _               => Some(s"$path is not a regular file (mode 0${Integer.toOctalString(mode & 0xffff)})")

  /** One config file as read: `None` = no such file, `Left` = why it is not used. */
  final case class Read(path: String, text: Option[Either[String, String]])

  /**
   * The tree the swc readers parse (`None` = nothing to parse) and the
   * warnings of the merge itself, each with the file at fault.
   */
  final case class Layered(json: Option[String], warnings: List[(String, String)], overlaid: Boolean):
    def label(system: Read, overrides: Read): String =
      if overlaid then s"${system.path} + ${overrides.path}" else system.path

  /** `over`'s top level cut to [[Overridable]], plus one warning per key dropped with a reason. */
  def allowed(path: String, over: Json): (Map[String, Json], List[String]) =
    over match
      case Json.Obj(fields) =>
        val warnings = fields.keys.toList.sorted.flatMap { k =>
          if Overridable(k) || Foreign(k) then None
          else if SystemOnly(k) then Some(s"config: $path: $k is read from /etc/swc/config.json only; ignored")
          else Some(s"config: $path: $k is not an overridable key; ignored")
        }
        (fields.filter((k, _) => Overridable(k)), warnings)
      case _ => (Map.empty, List(s"config: $path: top level is not an object; ignored"))

  private def parseJson(text: String): Either[String, Json] =
    try Right(readFromString[Json](text, Json.readerConfig)(using Json.codec))
    catch case NonFatal(e) => Left(s"invalid JSON (${e.getMessage})")

  /**
   * `/etc/swc/config.json` < `overrides.json`. Without an overlay (no file,
   * not trusted, nothing allowed in it) the system file's text goes to the
   * readers verbatim.
   */
  def layer(system: Read, overrides: Read): Layered =
    val warnings = List.newBuilder[(String, String)]
    system.text.foreach(_.left.foreach(why => warnings += system.path -> s"config: $why; ignored"))
    val over: Map[String, Json] = overrides.text match
      case None => Map.empty
      case Some(Left(why)) =>
        warnings += overrides.path -> s"config: $why; ignored"
        Map.empty
      case Some(Right(text)) =>
        parseJson(text) match
          case Left(why) =>
            warnings += overrides.path -> s"config: ${overrides.path}: $why; ignored"
            Map.empty
          case Right(j) =>
            val (kept, dropped) = allowed(overrides.path, j)
            dropped.foreach(w => warnings += overrides.path -> w)
            kept
    val systemText = system.text.flatMap(_.toOption)
    if over.isEmpty then Layered(systemText, warnings.result(), overlaid = false)
    else
      val base = systemText.map(parseJson) match
        case None => Json.Obj(Map.empty)
        case Some(Right(o: Json.Obj)) => o
        case Some(Right(_)) =>
          warnings += system.path -> s"config: ${system.path}: top level is not an object; ignored"
          Json.Obj(Map.empty)
        case Some(Left(why)) =>
          warnings += system.path -> s"config: ${system.path}: $why; ignored"
          Json.Obj(Map.empty)
      val merged = JsonOverlay.deep(base, Json.Obj(over))
      Layered(Some(writeToString[Json](merged)(using Json.codec)), warnings.result(), overlaid = true)
