package core.state

import kyo.*
import core.chat.{ChatLine, ChatRole}
import core.input.*
import core.windows.WindowId

/**
 * The agent view's scratch slot, pure side.
 *
 * The sidecar's toplevel lives outside every workspace's `WindowList`: it is
 * not tiled, not cycled, not moved, and `list-windows` does not show it.
 * [[toggle]] is `Super+A` and IPC `agent-toggle`. The slot binds to the client
 * pid the shell reported ([[setClaimant]]), never to `app_id` alone: any client
 * may set `app_id agentica` ([[claim]]). The scene side is `compositor.Scratch`.
 */
object ScratchHandler:

  type Effects = Var[CompositorState] & Emit[ShellEffect]

  /** The empty-slot line in the chat overlay. */
  val NotEnabledLine = "Agentic workflow is not enabled"

  /** The `app_id` the sidecar sets. Logged when a stranger sets it, never trusted. */
  val AgentAppId = "agentica"

  private def setSlot(f: ScratchSlot => ScratchSlot)(using Frame): Unit < Var[CompositorState] =
    Var.update[CompositorState](s => s.copy(scratch = f(s.scratch))).unit

  /** Shown: hide and restore focus. Hidden: show and focus. Empty: the overlay line. Locked: nothing. */
  def toggle(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- (s.locked, s.scratch.window) match
             case (true, _)        => EventHandler.noOp
             case (_, None)        => notEnabled
             case (_, Some(id))    => if s.scratch.shown then hide(id) else show(id)
    yield ()

  /** The shell knows the sidecar's pid: it spawned it, or read `ui.pid`. */
  def setClaimant(pid: Int)(using Frame): Unit < Var[CompositorState] =
    setSlot(_.copy(claimant = Some(pid)))

  /**
   * The claim rule, at map time. `true`: `id` entered the slot, parked, and
   * joins no workspace. `false`: `id` tiles normally. An unknown pid never
   * matches, and a window a workspace already holds stays there.
   */
  def claim(id: WindowId, appId: Option[String], clientPid: Option[Int])(using Frame): Boolean < Effects =
    for
      s <- Var.get[CompositorState]
      isClaimant = clientPid.isDefined && clientPid == s.scratch.claimant
      claimed <-
        if isClaimant && s.scratch.window.isDefined then
          warn(s"second window from the agent view's pid ${clientPid.mkString}: tiled, slot occupied").andThen(false)
        else if isClaimant && s.findWindow(id).isEmpty then
          setSlot(_.copy(window = Some(id), shown = false, restoreFocus = None))
            .andThen(Emit.value(ShellEffect.HideScratch(id))).andThen(true)
        else if appId.contains(AgentAppId) then
          warn(s"app_id $AgentAppId from pid ${clientPid.fold("unknown")(_.toString)}, not the agent view's: tiled").andThen(false)
        else (false: Boolean < Effects)
    yield claimed

  /** The window unmapped or closed: empty the slot; a shown window gives the focus back. */
  def windowGone(id: WindowId)(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- if !s.scratch.window.contains(id) then EventHandler.noOp
           else
             val shown = s.scratch.shown
             for
               _ <- setSlot(_.copy(window = None, shown = false, restoreFocus = None))
               _ <- if shown then Emit.value(ShellEffect.HideScratch(id)).andThen(restoreFocus(s.scratch.restoreFocus))
                    else EventHandler.noOp
             yield ()
    yield ()

  /**
   * A lock while shown hides the view. The keyboard stays with the lock
   * surface; `SessionLockHandler.unlock` gives it back from the focus model.
   */
  def hideForLock(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- s.scratch.window match
             case Some(id) if s.scratch.shown =>
               setSlot(_.copy(shown = false, restoreFocus = None)).andThen(Emit.value(ShellEffect.HideScratch(id)))
             case _ => EventHandler.noOp
    yield ()

  /**
   * Every accepted lock tells the agent view, shown or hidden, so it
   * can wipe what it shows. Only while the slot holds its window: the window's
   * client is connected, so the pid is still the claimant's and not a reused
   * one. A `toggle` never emits it.
   */
  def lockCue(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- (s.scratch.window, s.scratch.claimant) match
             case (Some(_), Some(pid)) if pid > 0 => Emit.value(ShellEffect.LockCue(pid)).unit
             case _                               => EventHandler.noOp
    yield ()

  /**
   * Whether the shell executes `effect` now. While the view is shown
   * it keeps the keyboard (design round 2, "input grabbed"): a chord or a map
   * that moves workspace focus updates the model, not the seat, and [[hide]]
   * gives the keyboard back from the model. Read after the pipeline, so the
   * pipeline's own show and hide pass.
   */
  def allowedWhileShown(s: CompositorState, effect: ShellEffect): Boolean =
    s.scratch.window.filter(_ => s.scratch.shown) match
      case None => true
      case Some(view) => effect match
        case ShellEffect.SetKeyboardFocus(id) => id == view
        case ShellEffect.ClearKeyboardFocus   => false
        // `close-focused` names the model's window, which the view hides from the operator.
        case ShellEffect.CloseWindow(id)      => !s.activeFocusModel.focused.contains(id)
        case _                                => true

  /**
   * How [[KeyActionHandler.perform]] treats a chord while the view
   * is shown — design round 2 item 1's table. `Unchanged` runs the action
   * exactly as hidden (`ToggleAgent` itself, and every session/media/gamma
   * chord that neither moves a window the operator cannot see nor changes
   * what a workspace shows). `HideThenAct` runs [[hideBeforeChord]] first:
   * a workspace/output-focus change or a spawn would otherwise happen behind
   * the view. `NotExecuted` does not run at all: a model focus/move/layout/
   * close chord would act on the hidden workspace's windows.
   */
  enum ChordWhileShown:
    case Unchanged, HideThenAct, NotExecuted

  /**
   * `MoveToWorkspaceAndFollow` and `JumpToUrgent` can switch the shown
   * workspace exactly as `SwitchWorkspace` does, so they hide first the same
   * way; `ShowKeybindings` spawns a terminal the same way `SpawnTerminal`
   * does, so it hides first too (`Choice:`, not named in the design table).
   */
  def chordWhileShown(action: Action): ChordWhileShown =
    import ChordWhileShown.*
    action match
      case _: SwitchWorkspace | PrevWorkspace | NextWorkspace | PreviousWorkspace
         | _: FocusOutput | FocusOutputNext | FocusOutputPrev
         | _: MoveToWorkspaceAndFollow | JumpToUrgent
         | SpawnTerminal | OpenLauncher | ShowKeybindings => HideThenAct
      case CloseFocused | FocusNext | FocusPrev | FocusHistoryBack
         | SwapNext | SwapPrev | MoveToMaster
         | ToggleFloating | ToggleFullscreen | Minimize | RestoreMinimized
         | _: ToggleMaximize | ToggleOnTop
         | _: MoveToWorkspace | _: MoveToOutput | MoveToNextOutput
         | IncreaseMasterRatio | DecreaseMasterRatio | IncreaseMasterCount | DecreaseMasterCount
         | NextLayout | PrevLayout => NotExecuted
      case _ => Unchanged

  /** The "hide then act" path — the view's own [[hide]], before the action runs. */
  def hideBeforeChord(id: WindowId)(using Frame): Unit < Effects = hide(id)

  /** The view window while shown — the one window the pointer still enters. */
  def shownView(s: CompositorState): Option[WindowId] =
    s.scratch.window.filter(_ => s.scratch.shown)

  /**
   * A press on another window while shown (another output's, the
   * view covers its own): the view's own [[hide]], then the press as hidden.
   */
  def hideBeforePress(id: WindowId)(using Frame): Unit < Effects = hide(id)

  /** No focused output: nothing to show over, the slot stays hidden. */
  private def show(id: WindowId)(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- s.focusedOutput match
             case None => EventHandler.noOp
             case Some(oid) =>
               for
                 // Both swallow every key: left open, the view would get none.
                 _ <- if s.launcherText.isDefined then LauncherHandler.closeLauncher else EventHandler.noOp
                 _ <- if s.chat.open then ChatHandler.closeChat else EventHandler.noOp
                 _ <- setSlot(_.copy(shown = true, restoreFocus = s.activeFocusModel.focused))
                 _ <- Emit.value(ShellEffect.ShowScratch(id, oid))
                 _ <- Emit.value(ShellEffect.SetKeyboardFocus(id))
               yield ()
    yield ()

  private def hide(id: WindowId)(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- setSlot(_.copy(shown = false, restoreFocus = None))
      _ <- Emit.value(ShellEffect.HideScratch(id))
      _ <- restoreFocus(s.scratch.restoreFocus)
    yield ()

  /**
   * Back to `target` when the focused output's active workspace still shows it
   * (the model follows); else, the window closed or the workspace changed, to
   * what the focus model holds now.
   */
  private def restoreFocus(target: Option[WindowId])(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- target.filter(id => s.activeWindowList.get(id).exists(_.shown)) match
             case Some(id) =>
               Var.set(s.updateFocusedWorkspace(ws => ws.copy(focus = ws.focus.focus(id, ws.windows))))
                 .andThen(Emit.value(ShellEffect.SetKeyboardFocus(id)))
             case None => EventHandler.emitFocusChange(s.activeFocusModel)
    yield ()

  /** The overlay's toggle with the line in it, once: a reopen does not stack a second copy. */
  private def notEnabled(using Frame): Unit < Effects =
    val line = ChatLine(ChatRole.Error, NotEnabledLine)
    for
      s <- Var.get[CompositorState]
      _ <- if s.chat.open || s.chat.transcript.lastOption.contains(line) then EventHandler.noOp
           else Var.set(s.copy(chat = s.chat.append(line))).unit
      _ <- ChatHandler.openChat
    yield ()

  private def warn(message: String)(using Frame): Unit < Emit[ShellEffect] =
    Emit.value(ShellEffect.Warning(message)).unit
