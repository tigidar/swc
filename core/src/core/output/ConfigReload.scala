package core.output

import core.chat.AgentConfig
import core.config.{ConfigKeys, ConfigOverrides, CursorConfig, LiveSettings, WindowRulesConfig}
import core.input.{KeyboardConfig, PointerConfig}
import core.ipc.IpcSocketsConfig
import core.windows.{Decoration, FocusCue}
import swc.ipc.{Err, IpcResponse, Ok}

/**
 * `Super+Ctrl+R` / `swcmsg reload-config` re-read the desktop
 * config with the start-up readers ([[OutputConfig.parse]],
 * [[ScreenCycleConfig.parse]]) and re-apply it to the connected outputs.
 *
 * Unlike the start-up read, a reload is all or nothing: an unreadable file or
 * any reader warning keeps the running configuration (no partial apply).
 */
object ConfigReload:

  /** The parts of the config file swc applies. */
  final case class Loaded(outputs: Map[String, OutputConfig], screenCycle: ScreenCycleConfig)

  /**
   * `text`: the file's contents, or why it could not be read. `Left` = the
   * error lines to log; the running configuration stays. `runtimeDir`:
   * `$XDG_RUNTIME_DIR`, passed through to [[AgentConfig.parse]] — `core`
   * never reads the environment itself.
   */
  def parse(text: Either[String, String], runtimeDir: Option[String] = None): Either[List[String], Loaded] =
    text match
      case Left(why) => Left(List(s"config: $why"))
      case Right(json) =>
        val (outputs, outputWarnings) = OutputConfig.parse(json)
        val (cycle, cycleWarnings)    = ScreenCycleConfig.parse(json)
        // A bad live key (`"gamma": "x"`) fails the reload too.
        val liveWarnings              = LiveSettings.parse(json)._2
        // So does a bad `keyboard` value; a keymap libxkbcommon
        // rejects is not a parse warning (logged per keyboard, the rest applies).
        val keyboardWarnings          = KeyboardConfig.parse(json)._2
        // And a bad `cursor` value; a theme that does not load is not.
        val cursorWarnings            = CursorConfig.parse(json)._2
        // Every other section reader's warnings fail the reload too
        // (a device that does not support a setting, a keymap libxkbcommon
        // rejects and a cursor theme that does not load stay apply-time log
        // lines, not parse warnings).
        val pointerWarnings     = PointerConfig.parse(json)._2
        val focusWarnings       = FocusCue.parse(json)._2
        val windowRulesWarnings = WindowRulesConfig.parse(json)._2
        val agentWarnings       = AgentConfig.parse(json, runtimeDir)._2
        val decorationWarnings  = Decoration.parse(json)._2
        val ipcSocketsWarnings  = IpcSocketsConfig.parse(json)._2
        // A key path no section reader asks for (a typo) rejects
        // the reload too; the readers above still name a bad value's own warning.
        val keyWarnings         = ConfigKeys.unknown(json)
        // The readers report invalid JSON and a non-object top level: once is enough.
        val errors = (outputWarnings ++ cycleWarnings ++ liveWarnings ++ keyboardWarnings ++ cursorWarnings
          ++ pointerWarnings ++ focusWarnings ++ windowRulesWarnings ++ agentWarnings ++ decorationWarnings
          ++ ipcSocketsWarnings ++ keyWarnings).distinct
        if errors.isEmpty then Right(Loaded(outputs, cycle)) else Left(errors)

  /**
   * A reload of `/etc/swc/config.json` < `overrides.json`. `Left` =
   * the file(s) at fault and the error lines; the running configuration
   * stays. `Right` = the label for the applied line, the merged tree's text,
   * and what it loads. Any merge warning (an untrusted overrides file, a
   * system-only key in it, invalid JSON in either) fails the reload like a
   * reader warning does.
   */
  def parseLayered(system: ConfigOverrides.Read, overrides: ConfigOverrides.Read, runtimeDir: Option[String] = None)
      : Either[(String, List[String]), (String, String, Loaded)] =
    val layered = ConfigOverrides.layer(system, overrides)
    if layered.warnings.nonEmpty then
      Left((layered.warnings.map(_._1).distinct.mkString(" + "), layered.warnings.map(_._2)))
    else
      layered.json match
        case None => Left((system.path, List(s"config: ${system.path}: no such file")))
        case Some(json) =>
          parse(Right(json), runtimeDir) match
            case Right(loaded) => Right((layered.label(system, overrides), json, loaded))
            case Left(errors) =>
              // The system file alone clean: the overlay brought the bad value.
              val systemClean = system.text.flatMap(_.toOption).forall(t => parse(Right(t), runtimeDir).isRight)
              Left((if layered.overlaid && systemClean then overrides.path else system.path, errors))

  /**
   * The transform a reload commits: the configured one, else `normal` (an
   * entry dropped from the file undoes its rotation).
   */
  def transform(cfg: Option[OutputConfig]): OutputConfig.Transform =
    cfg.flatMap(_.transform).getOrElse(OutputConfig.Transform.Normal)

  /** The scale a reload commits: the configured one, else `1.0` (a dropped entry undoes it, like the transform). */
  def scale(cfg: Option[OutputConfig]): Double =
    cfg.flatMap(_.scale).getOrElse(1.0)

  /**
   * `mirror` is set at output bring-up only, so an entry that adds or
   * removes it needs a restart. `running`: the output is a mirror now. A new
   * source for a running mirror is not a change here: a reload already moves
   * the scene output to the source the file names.
   */
  def mirrorChanged(running: Boolean, cfg: Option[OutputConfig]): Boolean =
    running != cfg.exists(_.mirror.isDefined)

  /** What a reload commits to one output; `None` fields are left as they are. */
  final case class Commit(
      mode: Option[CommitLog.Mode],
      transform: Option[OutputConfig.Transform],
      scale: Option[Double]
  ):
    def isEmpty: Boolean = mode.isEmpty && transform.isEmpty && scale.isEmpty

  /**
   * Only what differs from the output's current state, so an unchanged output
   * gets no commit (no modeset: a needless one can leave beast's
   * HDMI dark). `wanted` = the mode `ModeSelect` picks; `None` = no mode list.
   * Scale compares as `Float`, what `wlr_output.scale` holds.
   */
  def commit(
      current: Option[CommitLog.Mode],
      currentTransform: OutputConfig.Transform,
      currentScale: Float,
      wanted: Option[CommitLog.Mode],
      cfg: Option[OutputConfig]
  ): Commit =
    val t = transform(cfg)
    val s = scale(cfg)
    Commit(wanted.filter(w => !current.contains(w)), Option.when(t != currentTransform)(t),
      Option.when(s.toFloat != currentScale)(s))

  /**
   * What a power-on commits beside `enabled` and the configured mode,
   * which it sets as it always has: what [[commit]] would, so a reload while
   * off is applied late, and an unchanged output gets neither key.
   */
  def powerOn(currentTransform: OutputConfig.Transform, currentScale: Float, cfg: Option[OutputConfig]): Commit =
    commit(None, currentTransform, currentScale, None, cfg)

  /** The file at fault and its errors: the journal line's text and the IPC reply's message. */
  def failure(path: String, errors: List[String]): String =
    s"$path: ${errors.mkString("; ")}; running configuration kept"

  def failedLine(path: String, errors: List[String]): String =
    s"[compositor] reload-config: ${failure(path, errors)}"

  /** What a reload could not apply to the live devices, one item each for [[partial]]. */
  def keymapNotApplied(c: KeyboardConfig): String = s"keyboard layout '${c.layout}' variant '${c.variant}'"
  def cursorNotApplied(c: CursorConfig): String   = s"cursor theme '${c.theme}'"
  def outputNotApplied(name: String): String      = s"output $name commit"
  /** A `gamma` change that reached an output's LUT but did not commit (LUT size 0). */
  def gammaNotApplied(name: String): String       = s"output $name gamma"

  /**
   * The items for what a reload runs without: a mode the connector does
   * not offer (the output runs the preferred mode; a headless output lists none,
   * so it offers none), and the keys read at start-up only. A restart item repeats
   * on every reload until the restart.
   */
  def modeNotApplied(name: String, modes: List[(Int, Int, Int)], cfg: Option[OutputConfig]): Option[String] =
    val wanted = cfg.flatMap(_.mode)
    ModeSelect.choose(modes, wanted) match
      case ModeSelect.Choice.Preferred(Some(_)) => wanted.map(m => s"output $name mode ${m.render} not offered")
      case _                                    => None
  /** An overrides value of a `LiveSettings.privilegedKeys` key a reload below `Privileged` refused. */
  def privilegedNotApplied(key: String): String = s"$key (needs privileged)"
  val ipcSocketsNotApplied: String             = "ipcSockets (restart swc)"
  val agentuiCommandNotApplied: String         = "agentui.command (restart swc)"
  def mirrorNotApplied(name: String): String   = s"output $name mirror (restart swc)"

  /**
   * The file applied, these items did not (the previous keymap, theme
   * or mode stays). Never says `running configuration kept`: that phrase means
   * the whole file was refused, and a frontend tells the two apart by it.
   */
  def partial(label: String, notApplied: List[String]): String =
    s"$label: applied; not applied: ${notApplied.mkString("; ")}"

  /**
   * The `reload-config` reply — `Left` = the file at fault and its
   * errors, `Err`, so a frontend (`swcmsg`, the watcher, a widget) sees a
   * rejected write. `Right` = the applied file's label and what did
   * not apply at apply time: `Ok` only when nothing, else `Err` naming it.
   */
  def reply(outcome: Either[(String, List[String]), (String, List[String])]): IpcResponse =
    outcome match
      case Left((path, errors))       => Err(failure(path, errors))
      case Right((_, Nil))            => Ok
      case Right((label, notApplied)) => Err(partial(label, notApplied))

  /**
   * The `gamma-set`/`gamma-reset` reply — `failed` is the on
   * outputs that did not take the value (`Outputs.setGammaAllOutputs`'s
   * result, read from `Server.gammaNotApplied` right after the effect
   * runs). All outputs took it, or every output is off: `Ok`. Unlike
   * `reply`, there is no file label — these commands reload no file.
   */
  def gammaSetReply(failed: List[String]): IpcResponse =
    if failed.isEmpty then Ok else Err(s"not applied: ${failed.map(gammaNotApplied).mkString("; ")}")

  def appliedLine(path: String, loaded: Loaded): String =
    s"[compositor] reload-config: $path: ${loaded.outputs.size} output entries " +
      s"(${loaded.outputs.keys.toList.sorted.mkString(", ")}), " +
      s"start-up screen cycle ${if loaded.screenCycle.startup then "on" else "off"}, off ${loaded.screenCycle.offSeconds} s"
