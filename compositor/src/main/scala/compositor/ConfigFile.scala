package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{errno, stdlib}
import scala.scalanative.posix.errno.ENOENT
import scala.scalanative.posix.sys.stat
import scala.scalanative.posix.sys.statOps.statOps
import scala.scalanative.posix.unistd.getuid

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wlroots.*
import compositor.ffi.Helpers.*

import core.chat.AgentConfig
import core.config.{ConfigKeys, ConfigOverrides, CursorConfig, LiveSettings, ScratchSidecar, WindowRulesConfig}
import core.input.{KeyboardConfig, PointerConfig}
import core.ipc.IpcSocketsConfig
import core.windows.{Decoration, FocusCue}
import swc.ipc.Capability
import core.output.{CommitLog, ConfigReload, OutputConfig, OutputId, ScreenCycleConfig}
import core.state.EventHandler

private[compositor] object ConfigFile:
  import Server.*
  import Log.*

  /** `$SWC_CONFIG`, else `/etc/swc/config.json`. */
  private def configPath: String =
    Option(stdlib.getenv(c"SWC_CONFIG")).map(fromCString(_)).filter(_.nonEmpty)
      .getOrElse(OutputConfig.DefaultPath)

  /** The config file's text; `None` = no such file, `Left` = why it could not be read. */
  private def readConfigText(path: String): Option[Either[String, String]] =
    try Some(Right(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)), "UTF-8")))
    catch
      case _: java.nio.file.NoSuchFileException => None
      case e: Exception => Some(Left(s"cannot read $path: ${e.getMessage}"))

  private def env(name: CString): Option[String] = Option(stdlib.getenv(name)).map(fromCString(_))

  /** `$SWC_OVERRIDES`, else the XDG path; `None` = no way to name one. */
  private def overridesPath: Option[String] =
    ConfigOverrides.path(env(c"SWC_OVERRIDES"), env(c"XDG_CONFIG_HOME"), env(c"HOME"))

  /**
   * The overrides file, read only when it is owned by this
   * process's uid and not writable by group or others (`stat` follows a
   * symlink, so a link to someone else's file is refused too). A
   * FIFO or oversized file passes that trust check (it is still owned by
   * this uid) but would block or stall `readConfigText`, so its type and
   * size are checked first.
   */
  private def readOverrides(): ConfigOverrides.Read =
    overridesPath match
      case None => ConfigOverrides.Read("overrides.json", None)
      case Some(path) =>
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
                  case None      => ConfigOverrides.Read(path, readConfigText(path))
        }

  /**
   * `/etc/swc/config.json` / `$SWC_CONFIG` get the same type and
   * size check as the overrides file before `readConfigText` — no ownership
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
          case None      => readConfigText(path)
    }

  /**
   * Read the desktop config once. A missing file is not an error;
   * every parse warning goes to stderr. Sets `outputConfigs` and
   * the screen-cycle fields of `config`. The readers parse
   * `/etc/swc/config.json` < `overrides.json` ([[ConfigOverrides.layer]]).
   */
  def readConfig(): Unit =
    val system = ConfigOverrides.Read(configPath, readSystemConfig(configPath))
    val overrides = readOverrides()
    val layered = ConfigOverrides.layer(system, overrides)
    layered.warnings.foreach((_, w) => logLine(s"[compositor] $w"))
    // The grant is read from the system file itself, not the merged
    // tree — an unreadable one is the narrowest grant, and the line names the socket.
    val (grants, grantWarnings) = IpcSocketsConfig.atStartUp(system.text)
    grantWarnings.foreach(w => logLine(s"[compositor] $w"))
    ipcGrants = grants
    layered.json.foreach { json =>
      val path = layered.label(system, overrides)
      // A key path no reader below asks for (a typo); boot warns and goes on.
      ConfigKeys.unknown(json).foreach(w => logLine(s"[compositor] $w"))
      val (outputs, warnings) = OutputConfig.parse(json)
      warnings.foreach(w => logLine(s"[compositor] $w"))
      logLine(s"[compositor] config: $path: ${outputs.size} output entries (${outputs.keys.toList.sorted.mkString(", ")})")
      outputConfigs = outputs
      val (cycle, cycleWarnings) = ScreenCycleConfig.parse(json)
      cycleWarnings.foreach(w => logLine(s"[compositor] $w"))
      config = config.copy(screenCycleOffSeconds = cycle.offSeconds, startupScreenCycle = cycle.startup)
      logLine(s"[compositor] config: start-up screen cycle ${if cycle.startup then "on" else "off"}, off ${cycle.offSeconds} s")
      // pointer/touchpad settings; applied in InputDevices
      // as devices appear and again on reload-config.
      readPointer(json)
      logLine(PointerConfig.logLine(config.pointer))
      // xkb names and repeat; applied in InputDevices as keyboards appear.
      readKeyboard(json)
      // Cursor theme and size; the manager is created in initCursor.
      readCursor(json, system.path, if layered.overlaid then Some(overrides) else None)
      // Read before initProtocols, which creates the global or not.
      val (decorations, decorationWarnings) = Decoration.parse(json)
      decorationWarnings.foreach(w => logLine(s"[compositor] $w"))
      config = config.copy(decorations = decorations)
      readFocus(json)
      // The agent child; spawned on the first chat query.
      readAgent(json)
      // The sidecar's command; Main spawns it once.
      val (agentui, agentuiWarnings) = ScratchSidecar.parseCommand(json)
      agentuiWarnings.foreach(w => logLine(s"[compositor] $w"))
      Scratch.command = agentui
      logLine(s"[compositor] config: agentui.command ${agentui.fold("off (ui.pid)")(_.mkString(" "))}")
      // Window rules; checked at map time only.
      readWindowRules(json)
      // Idle, gamma, master stack, terminal — over the env vars.
      readLive(json, system.path, if layered.overlaid then Some(overrides) else None)
    }

  /**
   * The file's live keys win over the env-seeded `config`; one
   * line per key the file sets, naming the file it came from.
   * `readConfig` runs before the backend starts, so a `gamma` here reaches
   * `wm` in time for `Outputs.onNewOutput` to apply it as each output
   * comes up.
   */
  private def readLive(json: String, systemPath: String, overrides: Option[ConfigOverrides.Read]): Unit =
    val (live, liveWarnings) = LiveSettings.parse(json)
    liveWarnings.foreach(w => logLine(s"[compositor] $w"))
    val overridesKeys = overrides.flatMap(_.text).flatMap(_.toOption)
      .fold(Set.empty[String])(t => LiveSettings.keys(LiveSettings.parse(t)._1))
    LiveSettings.bootLines(live, overridesKeys, systemPath, overrides.fold("overrides.json")(_.path)).foreach(logLine)
    config = LiveSettings.boot(config, live)
    live.gamma.foreach(g => wm = wm.copy(gammaFactor = g))

  /**
   * A reload of the live keys — one line per changed key, then the
   * same effects the IPC setters emit (`LiveSettings.reload`).
   * Below `Privileged` the privileged keys come from `systemText` only;
   * returns the keys whose overrides value that refused.
   */
  private def reloadLive(json: String, systemText: Option[String], granted: Capability): List[String] =
    val running = LiveSettings.Running.of(config, wm)
    val system = systemText.fold(LiveSettings.empty)(t => LiveSettings.parse(t)._1)
    val (loaded, refused) = LiveSettings.atTier(granted, running, LiveSettings.parse(json)._1, system)
    LiveSettings.changes(running, loaded).foreach((k, o, n) => logLine(LiveSettings.reloadLine(k, o, n)))
    val merged = LiveSettings.merge(running, loaded)
    config = config.copy(masterStack = merged.masterStack, terminalCmd = merged.terminal)
    val (ns, effs, _) = EventHandler.run(config, wm)(LiveSettings.reload(running, loaded))
    commitState(ns)
    effs.foreach(Effects.executeEffect)
    refused

  /** `keyboard` sets `config.keyboard`; a reload re-applies it to every keyboard. */
  private def readKeyboard(json: String): Unit =
    val (keyboard, keyboardWarnings) = KeyboardConfig.parse(json)
    keyboardWarnings.foreach(w => logLine(s"[compositor] $w"))
    config = config.copy(keyboard = keyboard)

  /**
   * `XCURSOR_THEME` / `XCURSOR_SIZE` as the compositor was started
   * with — read once, before `Main.bootXcursor` `setenv`s the applied values.
   */
  private lazy val cursorEnv: CursorConfig.Keys =
    val (keys, warnings) = CursorConfig.fromEnv(env(c"XCURSOR_THEME"), env(c"XCURSOR_SIZE"))
    warnings.foreach(w => logLine(s"[compositor] $w"))
    keys

  /**
   * env < system file < overrides file sets `config.cursor`; one
   * line naming the source. No file: the env's values (`readConfig` calls
   * this only with a file, [[bootCursor]] covers the rest).
   */
  private def readCursor(json: String, systemPath: String, overrides: Option[ConfigOverrides.Read]): Unit =
    val (keys, warnings) = CursorConfig.parseKeys(json)
    warnings.foreach(w => logLine(s"[compositor] $w"))
    val overridesKeys = overrides.flatMap(_.text).flatMap(_.toOption)
      .fold(CursorConfig.Keys())(t => CursorConfig.parseKeys(t)._1)
    val (cursor, source) = CursorConfig.resolve(cursorEnv, keys, overridesKeys, systemPath,
      overrides.fold("overrides.json")(_.path))
    config = config.copy(cursor = cursor)
    cursorRead = true
    logLine(CursorConfig.bootLine(cursor, source))

  private var cursorRead = false

  /** No config file — the start-up env (else wlroots' default) is the cursor. */
  def bootCursor(): Unit =
    if !cursorRead then
      val cursor = cursorEnv.config
      config = config.copy(cursor = cursor)
      logLine(CursorConfig.bootLine(cursor, if cursorEnv == CursorConfig.Keys() then "default" else "env"))

  /** A reload's cursor — the file's keys over the start-up env. */
  private def reloadCursor(json: String): CursorConfig =
    CursorConfig.parseKeys(json)._1.orElse(cursorEnv).config

  /** `pointer`/`touchpad` set `config.pointer`; a reload re-applies it to every libinput pointer. */
  private def readPointer(json: String): Unit =
    val (pointer, pointerWarnings) = PointerConfig.parse(json)
    pointerWarnings.foreach(w => logLine(s"[compositor] $w"))
    config = config.copy(pointer = pointer)

  /** `focus`; applied at once (a reload redraws every cue). */
  private def readFocus(json: String): Unit =
    val (focus, focusWarnings) = FocusCue.parse(json)
    focusWarnings.foreach(w => logLine(s"[compositor] $w"))
    config = config.copy(focus = focus)
    logLine(FocusCue.logLine(focus))

  /**
   * `agent` sets `config.agent`; a reload applies it at the next
   * spawn (the next connect).
   */
  private def readAgent(json: String): Unit =
    val (agent, agentWarnings) = AgentConfig.parse(json, sys.env.get("XDG_RUNTIME_DIR"))
    agentWarnings.foreach(w => logLine(s"[compositor] $w"))
    config = config.copy(agent = agent)
    logLine(s"[compositor] config: agent ${agent.fold("off (echo)")(_.describe)}")

  /** `windowRules` sets `config.windowRules`; a reload applies it at the next map. */
  private def readWindowRules(json: String): Unit =
    val (rules, ruleWarnings) = WindowRulesConfig.parse(json)
    ruleWarnings.foreach(w => logLine(s"[compositor] $w"))
    config = config.copy(windowRules = rules)
    logLine(s"[compositor] config: windowRules ${rules.size} entries")
    // Under `off` a rule's `decorations` has no global to act on.
    Decoration.ignoredRulesLine(config.decorations, rules).foreach(logLine)

  /**
   * `Super+Ctrl+R` / `swcmsg reload-config`. Re-read the config;
   * an unreadable file or any reader warning keeps the running configuration
   * (`ConfigReload.parse`). Otherwise re-apply it to every connected output:
   * mode, transform and scale in one commit, only what differs (no needless
   * modeset; a scale-only commit sets no mode), then the layout
   * position (configured, else auto). An output that is off (screen-off, screen
   * cycle) gets its mode, transform and scale when it comes back on
   * (`Outputs.setOutputsEnabled`).
   * A `mirror` added or removed is logged, not applied (restart).
   * Both files are re-read; the failed line names the file at fault.
   * Returns the outcome for the IPC reply: `Left` = what `parseLayered`
   * rejected. `Right` = the applied file's label and what did not apply
   * (a mode not offered and the keys that need a restart too;
   * a changed `gamma` that reached no output, from `Outputs.setGammaAllOutputs`).
   * `granted` = the tier the reload runs at (the IPC connection's;
   * `Super+Ctrl+R` is `Privileged`); the second element = the privileged live
   * keys whose overrides value it refused (one `(needs privileged)` item each,
   * and the caller's alarm).
   */
  def reloadConfig(granted: Capability)
      : (Either[(String, List[String]), (String, List[String])], List[String]) =
    val system  = ConfigOverrides.Read(configPath, readSystemConfig(configPath))
    val outcome = ConfigReload.parseLayered(system, readOverrides(), env(c"XDG_RUNTIME_DIR"))
    outcome match
      case Left((path, errors)) =>
        logLine(ConfigReload.failedLine(path, errors))
        (Left((path, errors)), Nil)
      case Right((path, json, loaded)) =>
        // Sockets are created once at start-up; a reload never creates
        // or closes one, it only warns when the file now disagrees with what is
        // actually listening.
        val ipcSocketsChanged = IpcSocketsConfig.parse(json)._1 != ipcGrants
        if ipcSocketsChanged then
          logLine("[compositor] config: ipcSockets changed; restart swc to apply")
        // Spawned once at start; a reload never spawns or kills it.
        val agentuiCommandChanged = ScratchSidecar.parseCommand(json)._1 != Scratch.command
        if agentuiCommandChanged then
          logLine("[compositor] config: agentui.command changed; restart swc to apply")
        // Decorations applies; the mode is set before readWindowRules
        // (its ignored-rules line reads it) and re-decided after it (the rules).
        val decorations = Decoration.parse(json)._1
        val decorationReload = Decoration.reload(config.decorations, decorations, Decorations.manager != null)
        config = config.copy(decorations = decorations)
        logLine(ConfigReload.appliedLine(path, loaded))
        outputConfigs = loaded.outputs
        config = config.copy(screenCycleOffSeconds = loaded.screenCycle.offSeconds,
          startupScreenCycle = loaded.screenCycle.startup)
        readAgent(json)
        readFocus(json)
        readWindowRules(json)
        if Decorations.applyReload(decorationReload) then Decoration.reloadLine(decorationReload).foreach(logLine)
        // Cleared before the reload's effects run (a `gamma-set`/
        // `gamma-reset` between reloads left no stale failure behind).
        gammaNotApplied = Nil
        val refused = reloadLive(json, system.text.flatMap(_.toOption), granted)
        val gammaFailed = gammaNotApplied
        gammaNotApplied = Nil
        // A keymap libxkbcommon rejects is logged per keyboard; the rest applies.
        readKeyboard(json)
        val keymapApplied = InputDevices.reapplyKeyboardConfig()
        // A setting a device does not support is logged per device; the rest applies.
        readPointer(json)
        InputDevices.reapplyPointerConfig()
        // A changed theme or size replaces the xcursor manager; a
        // theme that does not load keeps the running one.
        val wantedCursor = reloadCursor(json)
        val cursorApplied = Main.reloadXcursor(wantedCursor)
        FocusCues.configChanged()
        val outputsNotApplied = outputPtrMap.values.toList.flatMap(reapplyOutput)
        // New sizes and positions to the core (retiles what moved), then the
        // layer surfaces' exclusive zones on the new geometry.
        Outputs.syncOutputGeometry()
        LayerShell.arrangeAllLayers()
        (Right((path, Option.unless(keymapApplied)(ConfigReload.keymapNotApplied(config.keyboard)).toList
          ++ Option.unless(cursorApplied)(ConfigReload.cursorNotApplied(wantedCursor)).toList
          ++ Option.when(ipcSocketsChanged)(ConfigReload.ipcSocketsNotApplied).toList
          ++ Option.when(agentuiCommandChanged)(ConfigReload.agentuiCommandNotApplied).toList
          ++ outputsNotApplied
          ++ gammaFailed.map(ConfigReload.gammaNotApplied)
          ++ refused.map(ConfigReload.privilegedNotApplied))), refused)

  /**
   * One output's share of [[reloadConfig]]. The items for the
   * reply: the backend refused the commit. A mirror that needs a restart,
   * a mode the connector does not offer (on or off, a power-on picks the same mode).
   */
  private def reapplyOutput(output: Ptr[WlrOutput]): List[String] =
    val name = fromCString(helper_output_get_name(output))
    val cfg = outputConfigs.get(name)
    val mirrorItem = Option.when(ConfigReload.mirrorChanged(mirrors.contains(name), cfg))(ConfigReload.mirrorNotApplied(name))
    if mirrorItem.isDefined then
      logLine(s"[compositor] config: output $name mirror changed; restart swc to apply")
    val modeItem = ConfigReload.modeNotApplied(name, Outputs.listedModes(output), cfg)
    val notApplied = if helper_output_get_enabled(output) != 0 then
      val buf = stackalloc[CInt](3)
      val current =
        if helper_output_current_mode(output, buf) != 0 then Some(CommitLog.Mode(buf(0), buf(1), buf(2))) else None
      val mode = Outputs.configuredMode(output)
      val wanted =
        if mode == null then None
        else
          helper_output_mode_info(mode, buf)
          Some(CommitLog.Mode(buf(0), buf(1), buf(2)))
      val currentTransform = OutputConfig.Transform.fromWlOutputTransform(helper_output_get_transform(output))
      val commit = ConfigReload.commit(current, currentTransform, helper_output_get_scale(output), wanted, cfg)
      if commit.isEmpty then
        logLine(s"[compositor] reload-config: output $name mode, transform and scale unchanged")
        None
      else
        val state = helper_output_state_create()
        if commit.mode.isDefined then helper_output_state_set_mode(state, mode)
        commit.transform.foreach(t => helper_output_state_set_transform(state, OutputConfig.Transform.wlOutputTransform(t)))
        commit.scale.foreach(s => helper_output_state_set_scale(state, s.toFloat))
        val committed = Outputs.commitLogged(output, state)
        helper_output_state_destroy(state)
        Option.unless(committed)(ConfigReload.outputNotApplied(name))
    else
      logLine(s"[compositor] reload-config: output $name is off: mode, transform and scale apply when it comes back on")
      None
    if mirrors.contains(name) then
      // Re-apply the scene position from the source's current
      // layout position (the source may have moved under this reload); the
      // mirror's own layout entry (an auto entry, set at bring-up) is left
      // alone — it is not what positions the rendered content.
      for
        src <- cfg.flatMap(_.mirror)
        srcOutput <- outputPtrMap.get(OutputId(src))
        sceneOutput = helper_scene_get_output(scene, output)
        if sceneOutput != null
      do
        val sx = helper_output_layout_get_x(outputLayout, srcOutput)
        val sy = helper_output_layout_get_y(outputLayout, srcOutput)
        helper_scene_output_set_position(sceneOutput, sx, sy)
    else
      // An output already in the layout is moved, not added twice.
      cfg.flatMap(_.position) match
        case Some((x, y)) => helper_output_layout_add(outputLayout, output, x, y)
        case None         => helper_output_layout_add_auto(outputLayout, output)
    mirrorItem.toList ++ modeItem.toList ++ notApplied.toList
