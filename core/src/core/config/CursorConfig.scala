package core.config

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json

/**
 * The `cursor` section of `/etc/swc/config.json` < `overrides.json`
 * — `cursor.theme` and `cursor.size` (`nix/modules/desktop-config.nix`). The
 * compositor's xcursor manager is created with them at start-up and replaced
 * on `reload-config`; the compositor exports the applied values as
 * `XCURSOR_THEME` / `XCURSOR_SIZE`, so a client it spawns afterwards agrees.
 *
 * Precedence: the `XCURSOR_*` env the compositor started with < the system
 * file < the overrides file.
 */
final case class CursorConfig(theme: String, size: Int)

object CursorConfig:

  /** wlroots' own default: `wlr_xcursor_manager_create(NULL, 24)`. */
  val default: CursorConfig = CursorConfig("default", 24)

  val SizeRange: (Int, Int) = (8, 256)

  /** Longest theme name accepted, in UTF-8 bytes: the name reaches libxcursor's path builder. */
  val MaxThemeBytes = 256

  /** The keys one source sets; `None` = not set (or dropped with a warning). */
  final case class Keys(theme: Option[String] = None, size: Option[Int] = None):
    def orElse(lower: Keys): Keys = Keys(theme.orElse(lower.theme), size.orElse(lower.size))
    def config: CursorConfig =
      CursorConfig(theme.getOrElse(default.theme), size.getOrElse(default.size))

  /**
   * The cursor settings, plus one warning per dropped or clamped value.
   * Never throws: invalid JSON gives the default and one warning. Missing or
   * null sections and keys are not warnings.
   */
  def parse(json: String): (CursorConfig, List[String]) =
    val (keys, warnings) = parseKeys(json)
    (keys.config, warnings)

  /** What `json` sets, before the defaults fill the rest. */
  def parseKeys(json: String): (Keys, List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          val warnings = List.newBuilder[String]
          val cursor = top.get("cursor") match
            case None | Some(Json.Null) => Map.empty[String, Json]
            case Some(Json.Obj(f))      => f
            case Some(j) =>
              warnings += s"config: cursor ${Json.show(j)} is not an object; ignored"
              Map.empty[String, Json]
          val theme = cursor.get("theme") match
            case None | Some(Json.Null) => None
            case Some(Json.Str(s)) =>
              themeProblem(s) match
                case Some(why) =>
                  warnings += s"config: cursor.theme $why; ignored"
                  None
                case None => Some(s)
            case Some(j) =>
              warnings += s"config: cursor.theme ${Json.show(j)} is not a string; ignored"
              None
          val size = cursor.get("size") match
            case None | Some(Json.Null) => None
            case Some(Json.Num(n)) if n.isWhole =>
              val (lo, hi) = SizeRange
              if n < lo then
                warnings += s"config: cursor.size $n is below $lo; clamped to $lo"
                Some(lo)
              else if n > hi then
                warnings += s"config: cursor.size $n is above $hi; clamped to $hi"
                Some(hi)
              else Some(n.toInt)
            case Some(j) =>
              warnings += s"config: cursor.size ${Json.show(j)} is not a whole number; ignored"
              None
          (Keys(theme, size), warnings.result())
        case _ => (Keys(), List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (Keys(), List(s"config: invalid JSON (${e.getMessage}); ignored"))

  /**
   * `XCURSOR_THEME` / `XCURSOR_SIZE` as the compositor found them at start-up.
   * An unusable value is dropped with a warning, like the file's.
   */
  def fromEnv(theme: Option[String], size: Option[String]): (Keys, List[String]) =
    val warnings = List.newBuilder[String]
    val t = theme.filter(_.nonEmpty).flatMap { s =>
      themeProblem(s) match
        case Some(why) => warnings += s"cursor: XCURSOR_THEME $why; ignored"; None
        case None      => Some(s)
    }
    val (lo, hi) = SizeRange
    val n = size.map(_.trim).filter(_.nonEmpty).flatMap { s =>
      s.toIntOption match
        case Some(v) if v < lo => warnings += s"cursor: XCURSOR_SIZE $v is below $lo; clamped to $lo"; Some(lo)
        case Some(v) if v > hi => warnings += s"cursor: XCURSOR_SIZE $v is above $hi; clamped to $hi"; Some(hi)
        case Some(v)           => Some(v)
        case None              => warnings += s"cursor: XCURSOR_SIZE '$s' is not a whole number; ignored"; None
    }
    (Keys(t, n), warnings.result())

  /** Why a theme name cannot be handed to the xcursor loader, if it cannot. */
  def themeProblem(s: String): Option[String] =
    val bytes = s.getBytes("UTF-8").length
    if s.trim.isEmpty then Some("is blank")
    else if s.exists(Character.isISOControl) then Some("holds a control character")
    else if bytes > MaxThemeBytes then Some(s"is $bytes bytes, longer than $MaxThemeBytes")
    else None

  /**
   * env < system < overrides, and which source each key came from:
   * `file` = the merged file's keys, `overridesFile` = the overrides file's
   * own keys (to name it), `env` = the start-up env's.
   */
  def resolve(env: Keys, file: Keys, overridesFile: Keys, systemPath: String, overridesPath: String)
      : (CursorConfig, String) =
    def source(fromFile: Boolean, fromOverrides: Boolean, fromEnv: Boolean): String =
      if fromOverrides then overridesPath
      else if fromFile then systemPath
      else if fromEnv then "env"
      else "default"
    val themeSrc = source(file.theme.isDefined, overridesFile.theme.isDefined, env.theme.isDefined)
    val sizeSrc  = source(file.size.isDefined, overridesFile.size.isDefined, env.size.isDefined)
    val label = if themeSrc == sizeSrc then themeSrc else s"theme: $themeSrc, size: $sizeSrc"
    (file.orElse(env).config, label)

  /**
   * The directories the xcursor loader searches (wlroots `xcursor.c`
   * `xcursor_library_path`): `XCURSOR_PATH`, else `$XDG_DATA_HOME/icons`
   * (`~/.local/share/icons`) and the built-in list; `~` is `$HOME`.
   */
  def searchPath(xcursorPath: Option[String], xdgDataHome: Option[String], home: Option[String]): List[String] =
    val raw = xcursorPath.getOrElse {
      val data = xdgDataHome.filter(_.startsWith("/")).getOrElse("~/.local/share")
      s"$data/icons:~/.icons:/usr/share/icons:/usr/share/pixmaps:~/.cursors:/usr/share/cursors/xorg-x11:/usr/X11R6/lib/X11/icons"
    }
    raw.split(':').toList.filter(_.nonEmpty).map { d =>
      if d.startsWith("~") then home.fold(d)(h => h + d.drop(1)) else d
    }

  /**
   * Whether `theme` names a theme on the search path: a `<dir>/<theme>/cursors`
   * or `<dir>/<theme>/index.theme`. Needed because wlroots never fails a load:
   * a theme it cannot find gives its built-in cursors (`wlr_xcursor_theme_load`,
   * `load_default_theme`). wlroots' `default` theme is always loadable.
   */
  def themeFound(theme: String, dirs: List[String], exists: String => Boolean): Boolean =
    theme == default.theme ||
      dirs.exists(d => exists(s"$d/$theme/cursors") || exists(s"$d/$theme/index.theme"))

  def describe(c: CursorConfig): String = s"theme ${c.theme} size ${c.size}"

  def bootLine(c: CursorConfig, source: String): String = s"[compositor] cursor: ${describe(c)} ($source)"

  def reloadLine(old: CursorConfig, now: CursorConfig): String =
    s"[compositor] reload-config: cursor ${describe(old)} → ${describe(now)}"

  def notLoadedLine(theme: String, kept: CursorConfig): String =
    s"[compositor] cursor: theme '$theme' not loaded; keeping ${describe(kept)}"
