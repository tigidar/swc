package strutlib

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{errno, stdio, stdlib}
import scala.scalanative.posix.errno.ENOENT
import scala.scalanative.posix.sys.stat
import scala.scalanative.posix.sys.statOps.statOps
import scala.scalanative.posix.unistd.getuid

import core.config.{AgentUiConfig, ConfigOverrides}
import core.config.ConfigOverrides.Read
import core.output.OutputConfig
import core.panel.{Edge, PanelLayer, StrutConfig, StrutLayers}

/**
 * The config files: paths from the environment,
 * the layered load with warnings logged and never fatal, the CLI's placement
 * overlay, and the atomic save. Moved out of `strut.Main`.
 * The layering itself is [[core.panel.StrutLayers]].
 */
object Config:

  def getenv(name: CString): Option[String] =
    Option(stdlib.getenv(name)).map(fromCString(_)).filter(_.nonEmpty)

  /** The legacy user file, read only while `overrides.json` has no `strut` section. */
  def legacyConfigPath: String =
    getenv(c"XDG_CONFIG_HOME").map(p => s"$p/strut/config.json")
      .orElse(getenv(c"HOME").map(h => s"$h/.config/strut/config.json"))
      .getOrElse(".config/strut/config.json")

  /** swc's declared defaults: `$SWC_CONFIG`, else `/etc/swc/config.json` (as the compositor reads it). */
  def systemConfigPath: String = getenv(c"SWC_CONFIG").getOrElse(OutputConfig.DefaultPath)

  /** swc's per-user file: `$SWC_OVERRIDES`, else `$XDG_CONFIG_HOME/swc/overrides.json`, else `$HOME/.config/swc/overrides.json`. */
  def overridesPath: String =
    ConfigOverrides.path(getenv(c"SWC_OVERRIDES"), getenv(c"XDG_CONFIG_HOME"), getenv(c"HOME"))
      .getOrElse(".config/swc/overrides.json")

  /** Where Apply writes: the `--config` file, else `overrides.json`. */
  def savePath(cliConfigPath: Option[String]): String = cliConfigPath.getOrElse(overridesPath)

  /** The config file's text; `None` = no such file, `Left` = why it could not be read. */
  def readConfigText(path: String): Option[Either[String, String]] =
    try Some(Right(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)), "UTF-8")))
    catch
      case _: java.nio.file.NoSuchFileException => None
      case e: Exception => Some(Left(s"cannot read $path: ${e.getMessage}"))

  private def read(path: String): Read = Read(path, readConfigText(path))

  /**
   * A user-writable file read the way the compositor reads
   * `overrides.json`: only when owned by this process's uid and
   * not writable by group or others (`stat` follows a symlink, so a link to
   * someone else's file is refused too).
   */
  def readOwned(path: String): Read =
    Zone {
      val st = alloc[stat.stat]()
      if stat.stat(toCString(path), st) != 0 then
        if errno.errno == ENOENT then Read(path, None)
        else Read(path, Some(Left(s"cannot stat $path (errno ${errno.errno})")))
      else
        ConfigOverrides.ownershipProblem(path, st.st_uid.toInt, st.st_mode.toInt, getuid().toInt) match
          case Some(why) => Read(path, Some(Left(why)))
          case None      => read(path)
    }

  /** The agentica window's policy file — `$SWC_AGENTUI_CONFIG`, else `/etc/swc/agentui.json`. */
  def agentUiPolicyPath: String = getenv(c"SWC_AGENTUI_CONFIG").getOrElse(AgentUiConfig.PolicyPath)

  /**
   * The agentica window's settings — the policy file's defaults
   * and allowlist < the `agentui` section of `overrides.json` (ownership
   * checked), both re-read on every call. Warnings come back for the caller
   * to log under its own prefix; never fatal.
   */
  def loadAgentUi(): AgentUiConfig.Loaded =
    AgentUiConfig.load(read(agentUiPolicyPath), readOwned(overridesPath))

  /**
   * `--config` if given (that one file, its top level the strut object),
   * else the `strut` sections of `/etc/swc/config.json` < `overrides.json`
   * ([[StrutLayers.load]]) — both re-read on every call, so SIGUSR2 sees
   * either file's edit. Every warning is logged naming its file; never fatal.
   */
  def loadConfig(cliConfigPath: Option[String]): StrutConfig =
    val loaded = cliConfigPath match
      case Some(path) => StrutLayers.loadFile(read(path))
      case None       => StrutLayers.load(read(systemConfigPath), read(overridesPath), read(legacyConfigPath))
    def log(line: String): Unit =
      Zone:
        stdio.fprintf(stdio.stderr, c"[strut] config: %s\n", toCString(line))
    loaded.warnings.foreach(log)
    if loaded.sources.isEmpty && loaded.warnings.isEmpty then
      log(cliConfigPath.fold(s"no ${StrutLayers.Key} section in $systemConfigPath or $overridesPath, defaults")(p =>
        s"$p: no file, defaults"))
    loaded.config

  /** The file's config with the CLI's placement flags over it — at start-up and on every SIGUSR2 re-read. */
  def effectiveConfig(
    configPath: Option[String],
    edge:       Option[Edge],
    thickness:  Option[Int],
    layer:      Option[PanelLayer],
    exclusive:  Option[Boolean]
  ): StrutConfig =
    val loaded = loadConfig(configPath)
    loaded.copy(panel = loaded.panel.copy(
      edge = edge.getOrElse(loaded.panel.edge),
      thickness = thickness.getOrElse(loaded.panel.thickness),
      layer = layer.getOrElse(loaded.panel.layer),
      exclusive = exclusive.getOrElse(loaded.panel.exclusive)
    ))

  /**
   * Persist `c` atomically — the whole text to a
   * temp file in the same directory, then `rename(2)` over the target, so a
   * reader (swc's `reload-config`, strut's own SIGUSR2, an editor) sees the
   * old file or the new one, never half of it. With `--config` the file is
   * strut's alone ([[StrutConfig.renderOver]]); otherwise `overrides.json`
   * is re-read immediately before the write and only its `strut` object is
   * replaced, sparse against `/etc/swc/config.json`'s
   * ([[StrutLayers.writeOver]]), so a concurrent swc write is not lost.
   * `Left` = why it could not be written.
   */
  def saveConfig(cliConfigPath: Option[String], c: StrutConfig): Either[String, String] =
    import java.nio.file.{Files, Paths, StandardCopyOption}
    val path   = savePath(cliConfigPath)
    val target = Paths.get(path)
    val tmp    = Paths.get(s"$path.strut.tmp")
    try
      Option(target.getParent).foreach(Files.createDirectories(_))
      val text = cliConfigPath match
        case Some(_) => Right(StrutConfig.renderOver(readConfigText(path).flatMap(_.toOption), c))
        case None =>
          val declared = StrutLayers.declared(read(systemConfigPath))
          readConfigText(path) match
            case Some(Left(why)) => Left(s"$why; not written")
            case existing        => StrutLayers.writeOver(path, existing.flatMap(_.toOption), StrutLayers.sparse(c, declared))
      text.map { t =>
        Files.write(tmp, t.getBytes("UTF-8"))
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        path
      }
    catch
      case e: Exception =>
        try Files.deleteIfExists(tmp) catch case _: Exception => ()
        Left(s"cannot write $path: ${e.getMessage}")
