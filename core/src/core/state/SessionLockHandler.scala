package core.state

import kyo.*
import core.input.*
import core.geometry.Rect
import core.output.OutputId

/**
 * Pure ext-session-lock-v1 state.
 *
 * `lock` / `unlock` / `lockClientGone` follow the wlroots lock object's
 * `new_lock` / `unlock` / `destroy` signals. While `locked`, input goes only
 * to the lock client: [[keyAction]] turns every chord but the media keys and
 * the VT switch into `Passthrough` (the seat's keyboard focus is the lock
 * surface), [[PointerHandler]] never focuses a window, and the shell drops the
 * window-focus effects other handlers still emit ([[allowedWhileLocked]]).
 * The focus model is left alone, so `unlock` restores the focus from before
 * the lock.
 */
object SessionLockHandler:

  type Effects = EventHandler.Effects

  /**
   * A client asks to lock. Accepted unless a live lock client already holds
   * the lock; a lock whose client died without `unlock` is replaced.
   */
  def lock(using Frame): Boolean < Effects =
    for
      s <- Var.get[CompositorState]
      accepted = !(s.locked && s.lockClientAlive)
      _ <- if !accepted then ((): Unit < Effects)
           else
             for
               _ <- if s.launcherText.isDefined then LauncherHandler.closeLauncher
                    else ((): Unit < Effects)
               _ <- if s.chat.open then ChatHandler.closeChat
                    else ((): Unit < Effects)
               _ <- ScratchHandler.hideForLock
               _ <- ScratchHandler.lockCue
               _ <- Var.update[CompositorState](_.copy(
                      locked = true, lockClientAlive = true, grabState = None, pointerFocus = None))
               _ <- Emit.value(ShellEffect.SessionLocked)
               // A lock is a session end for the agent's credentials.
               _ <- ChatHandler.wipeCredentials
             yield ()
    yield accepted

  /** The lock client unlocked: remove the cover, give the keyboard back. */
  def unlock(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- if !s.locked then EventHandler.noOp
           else
             for
               _ <- Var.set(s.copy(locked = false, lockClientAlive = false))
               _ <- Emit.value(ShellEffect.SessionUnlocked)
               _ <- EventHandler.emitFocusChange(s.activeFocusModel)
             yield ()
    yield ()

  /** The lock object died without `unlock`: the session stays locked. */
  def lockClientGone(using Frame): Unit < Effects =
    Var.update[CompositorState](_.copy(lockClientAlive = false)).unit

  /** The action a bound chord performs while locked. */
  def keyAction(action: Action): Action = action match
    case a: MediaAction => a
    case a: SwitchVt    => a
    case _              => Passthrough

  /** Whether the shell executes `effect` while the session is locked. */
  def allowedWhileLocked(effect: ShellEffect): Boolean = effect match
    case ShellEffect.SetKeyboardFocus(_) | ShellEffect.ClearKeyboardFocus |
         ShellEffect.PointerEnter(_, _, _) | ShellEffect.PointerMotion(_, _, _) |
         ShellEffect.ClearPointerFocus | ShellEffect.ShowLauncher |
         ShellEffect.ShowChat | ShellEffect.ShowScratch(_, _) => false
    case _ => true

  /**
   * The solid cover each output shows while locked, in layout coordinates:
   * every output, including one added after the lock; none when unlocked.
   */
  def covers(s: CompositorState): Map[OutputId, Rect] =
    if !s.locked then Map.empty
    else s.outputs.map((id, o) => id -> Rect(o.layoutX, o.layoutY, o.width, o.height))
