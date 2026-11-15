package core.state

import kyo.*
import core.input.*
import core.output.{Grim, WorkspaceId}

/**
 * Pure keybinding-action interpreter.
 *
 * Translates the [[core.input.Action]] a key resolves to (via the
 * `KeyBindingMap`) into state changes and [[ShellEffect]]s. This is the
 * dispatch hub: most actions delegate to the domain handlers
 * ([[WindowActions]], [[OutputHandler]], [[WorkspaceHandler]],
 * [[TilingHandler]], [[LauncherHandler]]); the media/gamma/help,
 * screenshot and close-focused actions are handled inline here. Returns whether the key was
 * consumed (`true`) or should fall through to the focused client
 * (`Passthrough`).
 */
object KeyActionHandler:

  def handleKey(event: KeyEvent)(using Frame): Boolean < EventHandler.Effects =
    for
      cfg <- Env.get[CompositorConfig]
      s   <- Var.get[CompositorState]
      action = cfg.keyBindings.dispatch(event)
      // While locked, every chord but the media keys reaches the lock surface.
      handled <- perform(if s.locked then SessionLockHandler.keyAction(action) else action)
    yield handled

  /**
   * Run `action`; `true` when it consumed the key.
   *
   * While the agent view is shown it keeps the keyboard, so a
   * chord that would otherwise act on the hidden workspace is gated by
   * [[ScratchHandler.chordWhileShown]] first — hidden, or the slot is empty,
   * every chord runs exactly as [[dispatch]] below (today's behaviour).
   */
  def perform(action: Action)(using Frame): Boolean < EventHandler.Effects =
    for
      cfg <- Env.get[CompositorConfig]
      s   <- Var.get[CompositorState]
      guard = if s.scratch.shown then ScratchHandler.chordWhileShown(action) else ScratchHandler.ChordWhileShown.Unchanged
      result <- guard match
        case ScratchHandler.ChordWhileShown.NotExecuted => true: Boolean < EventHandler.Effects
        case ScratchHandler.ChordWhileShown.HideThenAct =>
          s.scratch.window match
            case Some(id) => ScratchHandler.hideBeforeChord(id).andThen(dispatch(action, cfg))
            case None     => dispatch(action, cfg)
        case ScratchHandler.ChordWhileShown.Unchanged => dispatch(action, cfg)
    yield result

  private def dispatch(action: Action, cfg: CompositorConfig)(using Frame): Boolean < EventHandler.Effects =
    action match
      case SpawnTerminal   => Emit.value(ShellEffect.SpawnProcess(List(cfg.terminalCmd))).andThen(true)
      case ExitCompositor  => ChatHandler.endSession.andThen(true)
      case OpenLauncher    => LauncherHandler.openLauncher.andThen(true)
      case ToggleAgent     => ScratchHandler.toggle.andThen(true)
      case CloseFocused    => handleCloseFocused
      case FocusNext       => WindowActions.cycleFocus(1).andThen(true)
      case FocusPrev       => WindowActions.cycleFocus(-1).andThen(true)
      case FocusHistoryBack => WindowActions.focusHistoryBack.andThen(true)
      case JumpToUrgent    => UrgencyHandler.jumpToUrgent.andThen(true)
      case SwapNext        => WindowActions.swapFocused(1).andThen(true)
      case SwapPrev        => WindowActions.swapFocused(-1).andThen(true)
      case MoveToMaster    => WindowActions.moveFocusedToMaster.andThen(true)
      case ToggleFloating  => WindowActions.toggleFloating.andThen(true)
      case ToggleFullscreen => WindowActions.toggleFullscreen.andThen(true)
      case Minimize        => WindowActions.minimizeFocused.andThen(true)
      case RestoreMinimized => WindowActions.restoreMinimized.andThen(true)
      case ToggleMaximize(m) => WindowActions.toggleMaximizeFocused(m).andThen(true)
      case ToggleOnTop     => WindowActions.toggleOnTopFocused.andThen(true)
      case FocusOutput(i)  => OutputHandler.focusOutputByIndex(i).andThen(true)
      case FocusOutputNext => OutputHandler.focusOutputRelative(1).andThen(true)
      case FocusOutputPrev => OutputHandler.focusOutputRelative(-1).andThen(true)
      case SwitchWorkspace(ws)  => WorkspaceHandler.switchWorkspace(WorkspaceId(ws)).andThen(true)
      case MoveToWorkspace(ws)  => WorkspaceHandler.moveWindowToWorkspace(WorkspaceId(ws)).andThen(true)
      case MoveToWorkspaceAndFollow(ws) => WorkspaceHandler.moveWindowToWorkspaceAndFollow(WorkspaceId(ws)).andThen(true)
      case PrevWorkspace        => WorkspaceHandler.cycleWorkspace(-1).andThen(true)
      case NextWorkspace        => WorkspaceHandler.cycleWorkspace(1).andThen(true)
      case PreviousWorkspace    => WorkspaceHandler.restorePreviousWorkspace.andThen(true)
      case MoveToOutput(i)      => WorkspaceHandler.moveWindowToOutputByIndex(i).andThen(true)
      case MoveToNextOutput     => WorkspaceHandler.moveWindowToNextOutput.andThen(true)
      case IncreaseMasterRatio  => TilingHandler.adjustMasterRatio(0.05)
      case DecreaseMasterRatio  => TilingHandler.adjustMasterRatio(-0.05)
      case IncreaseMasterCount  => TilingHandler.adjustMasterCount(1)
      case DecreaseMasterCount  => TilingHandler.adjustMasterCount(-1)
      case NextLayout           => TilingHandler.cycleLayout(1)
      case PrevLayout           => TilingHandler.cycleLayout(-1)
      case action: MediaAction  => handleMediaKey(action)
      case action: GammaAction  => handleGammaKey(action)
      case ShowKeybindings      => handleShowKeybindings(cfg)
      case Screenshot           => handleScreenshot
      // A command line, so through `sh -c` (execvp takes no arguments in argv(0)).
      // While locked, SessionLockHandler.keyAction has already turned it into Passthrough.
      case LockScreen           => Emit.value(ShellEffect.SpawnProcess(List("sh", "-c", cfg.lockCmd))).andThen(true)
      case ReloadConfig         => Emit.value(ShellEffect.ReloadConfig).andThen(true)
      case TogglePanel          => Emit.value(ShellEffect.SpawnProcess(List("pkill", "-USR1", "-x", "strut"))).andThen(true)
      case SwitchVt(vt)         => Emit.value(ShellEffect.ChangeVt(vt)).andThen(true)
      case Passthrough          => false: Boolean < EventHandler.Effects

  private def handleCloseFocused(using Frame): Boolean < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.activeFocusModel.focused match
        case Some(id) => Emit.value(ShellEffect.CloseWindow(id))
        case None     => EventHandler.noOp
    yield true

  /** `grim` the focused output; none focused is a no-op (keeps focus). */
  private def handleScreenshot(using Frame): Boolean < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
        case Some(out) => Emit.value(ShellEffect.SpawnProcess(Grim.screenshot(out)))
        case None      => EventHandler.noOp
    yield true

  private def handleMediaKey(action: MediaAction)(using Frame): Boolean < Emit[ShellEffect] =
    val effect = action match
      case BrightnessUp      => ShellEffect.AdjustBrightness(10)
      case BrightnessDown    => ShellEffect.AdjustBrightness(-10)
      case KbdBrightnessUp   => ShellEffect.AdjustKbdBrightness(1)
      case KbdBrightnessDown => ShellEffect.AdjustKbdBrightness(-1)
      case VolumeUp    => ShellEffect.SpawnProcess(List("wpctl", "set-volume", "@DEFAULT_AUDIO_SINK@", "5%+"))
      case VolumeDown  => ShellEffect.SpawnProcess(List("wpctl", "set-volume", "@DEFAULT_AUDIO_SINK@", "5%-"))
      case VolumeMute  => ShellEffect.SpawnProcess(List("wpctl", "set-mute", "@DEFAULT_AUDIO_SINK@", "toggle"))
      case MicMute     => ShellEffect.SpawnProcess(List("wpctl", "set-mute", "@DEFAULT_AUDIO_SOURCE@", "toggle"))
      case MediaPlayPause => ShellEffect.SpawnProcess(List("playerctl", "play-pause"))
      case MediaNext      => ShellEffect.SpawnProcess(List("playerctl", "next"))
      case MediaPrev      => ShellEffect.SpawnProcess(List("playerctl", "previous"))
      case MediaStop      => ShellEffect.SpawnProcess(List("playerctl", "stop"))
    Emit.value(effect).andThen(true)

  private def handleGammaKey(action: GammaAction)(using Frame): Boolean < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      newGamma = action match
        case GammaUp    => Math.min(1.0f, s.gammaFactor + 0.1f)
        case GammaDown  => Math.max(0.1f, s.gammaFactor - 0.1f)
        case GammaReset => 1.0f
      _ <- Var.set(s.copy(gammaFactor = newGamma))
      _ <- Emit.value(ShellEffect.SetGamma(newGamma))
    yield true

  private def handleShowKeybindings(cfg: CompositorConfig)(using Frame): Boolean < Emit[ShellEffect] =
    Emit.value(ShellEffect.SpawnProcess(List(
      cfg.terminalCmd, "-T", "SWC Keybindings", "-e", "sh", "-c", HelpText.render(cfg.keyBindings.help ++ MouseBinding.help)
    ))).andThen(true)
