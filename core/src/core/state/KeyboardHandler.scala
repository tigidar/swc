package core.state

import kyo.*
import core.input.*

/**
 * Pure keyboard-event interpreter.
 *
 * Owns the keyboard domain that [[InputHandler.handle]] dispatches to:
 * keyboard-device lifecycle (`added` / `removed`, tracking the active
 * keyboard) and key routing (`keyPress` switches VTs on `XF86Switch_VT_n` first, then runs bound keysym → action through
 * [[KeyActionHandler]], swallowing keys while the launcher or chat is open and
 * otherwise forwarding unbound keys to the focused client; `keyRelease`
 * forwards). The pointer domain lives next door in [[PointerHandler]].
 */
object KeyboardHandler:

  type Effects = EventHandler.Effects

  // ── Device lifecycle ────────────────────────────────────────────────

  def added(id: KeyboardId)(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      newKeyboards  = if s.keyboards.contains(id) then s.keyboards else s.keyboards :+ id
      becomesActive = s.activeKeyboard.isEmpty
      _ <- Var.set(s.copy(keyboards = newKeyboards, activeKeyboard = s.activeKeyboard.orElse(Some(id))))
      _ <- if becomesActive then Emit.value(ShellEffect.SetActiveKeyboard(id))
           else ((): Unit < Emit[ShellEffect])
    yield ()

  def removed(id: KeyboardId)(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      newKeyboards = s.keyboards.filterNot(_ == id)
      newActive = s.activeKeyboard match
        case Some(aid) if aid == id => newKeyboards.headOption
        case other                  => other
      _ <- Var.set(s.copy(keyboards = newKeyboards, activeKeyboard = newActive))
      // The seat follows the keyboard that took over from the unplugged one.
      _ <- newActive match
        case Some(next) if !s.activeKeyboard.contains(next) => Emit.value(ShellEffect.SetActiveKeyboard(next))
        case _                                              => ((): Unit < Emit[ShellEffect])
    yield ()

  /** `wl_seat` capability bits: pointer (1) always; keyboard (2) while one
    * exists, or up front under SWC_VIRTUAL_INPUT=1, so unplugging
    * the last physical keyboard drops the bit. */
  def seatCapabilities(hasKeyboard: Boolean, virtualInput: Boolean): Int =
    1 | (if hasKeyboard || virtualInput then 2 else 0)

  // ── Key events ──────────────────────────────────────────────────────

  def keyPress(e: InputEvent.KeyPress)(using Frame): Unit < Effects =
    for
      _ <- markActive(e.keyboardId)
      s <- Var.get[CompositorState]
      overlayOpen = s.launcherText.isDefined || s.chat.open
      _ <- (VtSwitch.action(e.keysym), overlayOpen) match
        case (Some(vt), _) =>
          // A VT switch wins over the launcher and never reaches
          // the client; xkb already folded Ctrl+Alt into the keysym.
          KeyActionHandler.perform(vt).unit
        case (None, true) =>
          // Launcher or chat is open — the shell routes keys into
          // LauncherHandler / ChatHandler through InputHandler.handleKey
          // (keysym → LauncherInput conversion needs XKB/FFI).
          // Do not emit ForwardKeyToClient so the key is swallowed here.
          ((): Unit < Effects)
        case (None, false) =>
          for
            h1 <- KeyActionHandler.handleKey(KeyEvent(e.keysym, e.modifiers, Pressed))
            h2 <- if h1 then (true: Boolean < Effects)
                  else KeyActionHandler.handleKey(KeyEvent(e.rawKeysym, e.modifiers, Pressed))
            _  <- if h2 then ((): Unit < Effects)
                  else Emit.value(
                    ShellEffect.ForwardKeyToClient(e.keyboardId, e.time, e.keycode, true)
                  )
          yield ()
    yield ()

  def keyRelease(e: InputEvent.KeyRelease)(using Frame): Unit < Effects =
    Emit.value(ShellEffect.ForwardKeyToClient(e.keyboardId, e.time, e.keycode, false))

  private def markActive(id: KeyboardId)(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- Var.set(s.copy(activeKeyboard = Some(id)))
      _ <- Emit.value(ShellEffect.SetActiveKeyboard(id))
    yield ()
