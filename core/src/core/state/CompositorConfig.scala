package core.state

import core.input.{KeyBindingMap, KeyboardConfig, PointerConfig}
import core.layout.MasterStackConfig
import core.output.{OutputId, ScreenCycleConfig, WorkspaceId}

/**
 * Compositor configuration, injected via [[kyo.Env]] (read-only inside a
 * pipeline).
 *
 * Startup defaults, runtime-tunable via the control plane: the shell sets
 * them at start-up (env vars, then `/etc/swc/config.json` < `overrides.json`)
 * and changes some of them later — an IPC setter's [[ShellEffect]] or a
 * `reload-config` (`core.config.LiveSettings`). They are separate
 * from [[CompositorState]], which tracks the window manager's runtime state.
 */
case class CompositorConfig(
  keyBindings:   KeyBindingMap,
  terminalCmd:   String,
  windowRules:   List[WindowRule] = Nil,
  // Auto-lock idle timeout in milliseconds. When > 0, the compositor exits
  // (returning the session to the TTY login prompt) after this long with no
  // user input. 0 disables idle auto-exit. Set from COMPOSITOR_IDLE_SECONDS.
  idleTimeoutMs: Long = 0L,
  // Screen-off (DPMS) idle timeout in milliseconds. When > 0, the compositor
  // powers all outputs off — and nothing else: no lock, no suspend, no exit —
  // after this long with no user input; the next key/pointer event powers them
  // back on. This is independent of and gentler than `idleTimeoutMs`, and runs
  // "in all modes" whether or not auto-lock is configured. 0 disables. Set from
  // COMPOSITOR_SCREEN_OFF_SECONDS; defaults to ~7 minutes.
  screenOffTimeoutMs: Long = 420000L,
  // Off time of a screen cycle (`swcmsg screen-cycle` with no
  // argument, and the start-up cycle). `screenCycleOffSeconds` of
  // /etc/swc/config.json.
  screenCycleOffSeconds: Long = ScreenCycleConfig.DefaultOffSeconds,
  // One screen cycle after the last output bring-up.
  // `startupScreenCycle` of /etc/swc/config.json; default off.
  startupScreenCycle: Boolean = false,
  // libinput pointer and touchpad settings of
  // /etc/swc/config.json (`pointer.*`, `touchpad.*`). Applied to every
  // libinput pointer as it is added and again on `reload-config`.
  pointer: PointerConfig = PointerConfig.default,
  // `keyboard.xkb` / `keyboard.repeat`; applied to every keyboard
  // as it is added and again on `reload-config`.
  keyboard: KeyboardConfig = KeyboardConfig.default,
  // `cursor.theme` / `cursor.size` over the start-up `XCURSOR_*`;
  // the xcursor manager is created with it and replaced on `reload-config`.
  cursor: core.config.CursorConfig = core.config.CursorConfig.default,
  // What `Super+L` runs (through `sh -c`). Set from COMPOSITOR_LOCK_CMD.
  lockCmd: String = CompositorConfig.DefaultLockCmd,
  // The pipe-protocol agent child (`agent` of /etc/swc/config.json).
  // `None`: `AgentQuery` is answered by the echo backend.
  agent: Option[core.chat.AgentConfig] = None,
  // `decorations`; applied on reload-config.
  decorations: core.windows.Decoration.Mode = core.windows.Decoration.default,
  // `focus` (indicator, borderPx, shade); a reload applies it.
  focus: core.windows.FocusCue.Config = core.windows.FocusCue.default,
  // `layout.masterStack`; every workspace of an output added from
  // now on starts with it. A reload moves it and the workspaces still on the
  // old value (LiveSettings.retarget).
  masterStack: MasterStackConfig = MasterStackConfig.default
)

/**
 * A rule that controls how a new window is placed.
 *
 * When a window maps, rules are checked in order. The first rule
 * whose `appIdPattern` matches the window's appId is applied.
 *
 * @param appIdPattern  regex pattern matched against the window's appId
 * @param output        if Some, assign the window to this output (by name)
 * @param workspace     if Some, assign to this workspace on the target output
 * @param floating      if Some, set the window's floating state
 * @param follow        if Some(true) and the target workspace is not active on
 *                      the target output, switch that output to it on map
 *                      instead of mapping the window hidden
 * @param decorations   if Some, the xdg-decoration mode for the window under
 *                      `decorations: on`; decided at the initial
 *                      commit by [[core.windows.Decoration.modeFor]], not at map
 */
case class WindowRule(
  appIdPattern: String,
  output:       Option[String] = None,
  workspace:    Option[Int] = None,
  floating:     Option[Boolean] = None,
  follow:       Option[Boolean] = None,
  decorations:  Option[DecorationPref] = None
):
  private lazy val regex = appIdPattern.r

  /** Test if this rule matches the given appId. */
  def matches(appId: String): Boolean =
    regex.findFirstIn(appId).isDefined

/** A window rule's `decorations` — swc's title bar or the client's own. */
enum DecorationPref:
  case Server, Client

object DecorationPref:
  def parse(s: String): Option[DecorationPref] = s match
    case "server" => Some(Server)
    case "client" => Some(Client)
    case _        => None

object CompositorConfig:
  val DefaultLockCmd: String = "swaylock -f -c 000000"

  /** `COMPOSITOR_LOCK_CMD` when set and non-blank, else [[DefaultLockCmd]]. */
  def lockCmdFromEnv(value: Option[String]): String =
    value.filter(_.trim.nonEmpty).getOrElse(DefaultLockCmd)

  val default: CompositorConfig = CompositorConfig(
    keyBindings = KeyBindingMap.default,
    terminalCmd = "foot"
  )
