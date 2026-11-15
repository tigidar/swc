package swcmsg

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{errno, stdio, stdlib}
import scala.scalanative.posix.errno.ENOENT
import scala.scalanative.posix.sys.stat
import scala.scalanative.posix.sys.statOps.statOps
import scala.scalanative.posix.unistd.getuid

import core.config.ConfigOverrides
import core.output.{ConfigReload, OutputConfig}

/**
 * `swcmsg check-config [system-path] [overrides-path]`: the same
 * validator `reload-config` runs ([[ConfigReload.parseLayered]]), offline —
 * a writer (a settings popup, the agentui section) checks a candidate file
 * before it replaces `overrides.json`, with no running compositor needed.
 */
object CheckConfig:

  private def readText(path: String): Option[Either[String, String]] =
    try Some(Right(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)), "UTF-8")))
    catch
      case _: java.nio.file.NoSuchFileException => None
      case e: Exception => Some(Left(s"cannot read $path: ${e.getMessage}"))

  /**
   * The overrides file, read only when it is owned by this
   * process's uid and not writable by group or others — the same trust
   * check the compositor applies (`compositor.ConfigFile.readOverrides`), so
   * a check run as another user reports what the compositor would.
   * A FIFO or oversized file is refused before `readText` the same way.
   */
  private def readOverrides(path: String): ConfigOverrides.Read =
    Zone {
      val st = alloc[stat.stat]()
      if stat.stat(toCString(path), st) != 0 then
        if errno.errno == ENOENT then ConfigOverrides.Read(path, None)
        else ConfigOverrides.Read(path, Some(Left(s"cannot stat $path (errno ${errno.errno})")))
      else
        ConfigOverrides.fileProblem(path, st.st_mode.toInt, st.st_size.toLong) match
          case Some(why) => ConfigOverrides.Read(path, Some(Left(why)))
          case None =>
            ConfigOverrides.ownershipProblem(path, st.st_uid.toInt, st.st_mode.toInt, getuid().toInt) match
              case Some(why) => ConfigOverrides.Read(path, Some(Left(why)))
              case None      => ConfigOverrides.Read(path, readText(path))
    }

  /**
   * `/etc/swc/config.json` / `$SWC_CONFIG` get the same type and
   * size check as the overrides file before `readText` — no ownership
   * check, it is root's.
   */
  private def readSystemConfig(path: String): Option[Either[String, String]] =
    Zone {
      val st = alloc[stat.stat]()
      if stat.stat(toCString(path), st) != 0 then
        if errno.errno == ENOENT then None
        else Some(Left(s"cannot stat $path (errno ${errno.errno})"))
      else
        ConfigOverrides.fileProblem(path, st.st_mode.toInt, st.st_size.toLong) match
          case Some(why) => Some(Left(why))
          case None      => readText(path)
    }

  private def env(name: CString): Option[String] = Option(stdlib.getenv(name)).map(fromCString(_))

  /** One line on stdout, flushed. */
  private def say(line: String): Unit =
    Zone.acquire { implicit z =>
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
      stdio.fflush(stdio.stdout)
    }

  def run(systemArg: Option[String], overridesArg: Option[String]): Unit =
    val systemPath = systemArg.getOrElse(OutputConfig.DefaultPath)
    val overridesPath = overridesArg.orElse(
      ConfigOverrides.path(env(c"SWC_OVERRIDES"), env(c"XDG_CONFIG_HOME"), env(c"HOME")))

    val system = ConfigOverrides.Read(systemPath, readSystemConfig(systemPath))
    val overrides = overridesPath.fold(ConfigOverrides.Read("overrides.json", None))(readOverrides)

    ConfigReload.parseLayered(system, overrides, env(c"XDG_RUNTIME_DIR")) match
      case Right((label, _, _)) =>
        say(s"swcmsg: check-config: ok $label")
      case Left((path, errors)) =>
        say(ConfigReload.failedLine(path, errors))
        stdlib.exit(1)
