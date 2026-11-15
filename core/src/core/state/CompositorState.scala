package core.state

import core.input.KeyboardId
import core.output.{OutputId, OutputInfo, WorkspaceId, Workspace}
import core.windows.{WindowId, WindowList, FocusModel}
import core.layout.MasterStackConfig

/**
 * Pure, immutable snapshot of the compositor's logical state.
 *
 * Windows live inside per-output per-workspace structures. The global
 * state tracks outputs, which output is focused, the next window ID
 * to allocate, and the active grab.
 *
 * FFI handles (Ptr[WlDisplay], Ptr[WlrBackend], ...) and pointer maps
 * remain in the compositor shell — they are not part of the pure model.
 */
case class CompositorState(
  outputs:       Map[OutputId, OutputInfo],
  outputOrder:   List[OutputId],
  focusedOutput: Option[OutputId],
  nextId:        Long,
  grabState:     Option[GrabState],
  gammaFactor:   Float = 1.0f,
  launcherText:  Option[String] = None,  // None = closed, Some("") = open with empty input
  // PATH-scanned executables for the open launcher (empty when
  // closed) and the current best match for `launcherText`, re-ranked on
  // every keystroke. See core.launcher.PathSearch.
  launcherCandidates: Vector[String] = Vector.empty,
  launcherMatch:      Option[String] = None,
  // true from open until the scan's complete delivery or close.
  // A Submit while true is deferred (`launcherSubmitPending`) rather than
  // acted on against a partial candidate list.
  launcherScanning:      Boolean = false,
  launcherSubmitPending: Boolean = false,
  // The agent chat overlay (open flag, prompt, transcript).
  chat:            core.chat.ChatState = core.chat.ChatState.empty,
  keyboards:       List[KeyboardId]   = Nil,
  activeKeyboard:  Option[KeyboardId] = None,
  cursorX:         Double             = 0.0,
  cursorY:         Double             = 0.0,
  pointerFocus:    Option[WindowId]   = None,
  // The pointer is over a layer-shell surface (no WindowId — see
  // `core.input.SurfaceFocus`). Distinct from `pointerFocus`, whose readers
  // are window logic (grabs, focus, drag); this only gates PointerMotion vs
  // SurfaceEnter in PointerHandler.moved.
  pointerOnSurface: Boolean           = false,
  activatedWindow: Option[WindowId]   = None,
  // Monotonic-millisecond timestamp of the last real user input (key/pointer).
  // Used by idle detection to decide when to auto-exit (lock). Shares the
  // wlroots `time_msec` clock (CLOCK_MONOTONIC, 32-bit wrapping); see
  // IdleHandler.checkIdle for wrap-safe comparison.
  lastActivityMs:  Long               = 0L,
  // True while the outputs are powered off (DPMS) by the screen-off idle
  // timeout. Set by IdleHandler.checkScreenOff; cleared by the next real user
  // input (InputHandler.recordActivity), which also emits the power-on effect.
  screenOff:       Boolean            = false,
  // ext-session-lock-v1. `locked` holds until the lock client sends
  // `unlock`; a client that dies first leaves it set (`lockClientAlive` false),
  // and only then is a new lock accepted. See SessionLockHandler.
  locked:          Boolean            = false,
  lockClientAlive: Boolean            = false,
  // Windows that turned urgent, oldest first (the `Super+U`
  // order). Entries whose window is gone or no longer urgent are skipped.
  urgentOrder:     List[WindowId]     = Nil,
  // The button whose press started a `Super`-drag; its release
  // ends the grab and, like the press, is not sent to the client.
  dragButton:      Option[Int]        = None,
  // The last press on a title bar (window, time), for double click.
  lastBarClick:    Option[(WindowId, Long)] = None,
  // The agent view's window, outside every workspace. See ScratchHandler.
  scratch:         ScratchSlot        = ScratchSlot.empty
):

  /** The focused output's info, if any. */
  def focused: Option[OutputInfo] =
    focusedOutput.flatMap(outputs.get)

  /** The active workspace on the focused output, if any. */
  def activeWorkspace: Option[Workspace] =
    focused.map(_.active)

  /** The window list from the active workspace on the focused output. */
  def activeWindowList: WindowList =
    activeWorkspace.map(_.windows).getOrElse(WindowList.empty)

  /** The focus model from the active workspace on the focused output. */
  def activeFocusModel: FocusModel =
    activeWorkspace.map(_.focus).getOrElse(FocusModel.empty)

  /** The tiling config from the active workspace on the focused output. */
  def activeTilingConfig: MasterStackConfig =
    activeWorkspace.map(_.tilingConfig).getOrElse(MasterStackConfig.default)

  /** Update the focused output's active workspace. No-op if no focused output. */
  def updateFocusedWorkspace(f: Workspace => Workspace): CompositorState =
    focusedOutput match
      case None => this
      case Some(oid) =>
        outputs.get(oid) match
          case None => this
          case Some(out) =>
            copy(outputs = outputs.updated(oid, out.updateActive(f)))

  /** Update a specific output. No-op if output doesn't exist. */
  def updateOutput(oid: OutputId)(f: OutputInfo => OutputInfo): CompositorState =
    outputs.get(oid) match
      case None => this
      case Some(out) => copy(outputs = outputs.updated(oid, f(out)))

  /** Find which output and workspace a window belongs to. */
  def findWindow(id: WindowId): Option[(OutputId, WorkspaceId)] =
    // Search every output: an outer `collectFirst` whose case matches any
    // output stops at the first one.
    outputs.iterator.flatMap { (oid, out) =>
      out.workspaces.collectFirst {
        case (wsId, ws) if ws.windows.get(id).isDefined => (oid, wsId)
      }
    }.nextOption()

/**
 * The slot of the agent view's toplevel. `claimant` is the client pid
 * the shell reported for the sidecar; `restoreFocus` is the focus to go back
 * to when the shown view hides.
 */
case class ScratchSlot(
  window:       Option[WindowId],
  shown:        Boolean,
  restoreFocus: Option[WindowId],
  claimant:     Option[Int]
)

object ScratchSlot:
  val empty: ScratchSlot = ScratchSlot(None, false, None, None)

object CompositorState:
  val empty: CompositorState = CompositorState(
    outputs       = Map.empty,
    outputOrder   = Nil,
    focusedOutput = None,
    nextId        = 0L,
    grabState     = None
  )
