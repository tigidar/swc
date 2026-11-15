package strutlib

import scala.scalanative.unsafe.*

import core.input.KeySym
import core.panel.{EvdevKeys, PointerEvent, PointerSurface}
import core.widget.WidgetInput
import strutlib.ffi.Strut.*
import strutlib.Surface.{ConfigSurface, DetailSurface}

/** Pointer and keyboard drains over the shim's queues, moved out of `strut.Main`. */
object Input:

  /** Every queued pointer event, oldest first (kind, surface, x, y, button, pressed — strut_helpers.c). */
  def drainPointer(onPointer: PointerEvent => Unit): Unit =
    val e = stackalloc[CInt](6)
    while strut_pointer_next(e) != 0 do
      val surface = e(1) match
        case DetailSurface => PointerSurface.Detail
        case ConfigSurface => PointerSurface.Config
        case _             => PointerSurface.Panel
      e(0) match
        case 0 => onPointer(PointerEvent.Enter(surface, e(2), e(3)))
        case 1 => onPointer(PointerEvent.Leave)
        case 2 => onPointer(PointerEvent.Motion(e(2), e(3)))
        case _ => onPointer(PointerEvent.Button(e(4), e(5) != 0))

  /**
   * A key press or a keyboard focus change on a strut surface.
   * `sym`/`utf32` are the press under the compositor's keymap
   * (xkbcommon, `strut_helpers.c`), 0 when no keymap was loaded or the press
   * was injected; `shift` is xkb's effective Shift, `capsLock` its locked Caps.
   * A held key arrives again as a `Press` at the `repeat_info` rate.
   * `ctrl` is xkb's effective Ctrl, for the window's Ctrl+V paste.
   */
  enum KeyEvent:
    case Press(code: Int, shift: Boolean, capsLock: Boolean, sym: Int = 0, utf32: Int = 0, ctrl: Boolean = false)
    case Enter(surface: Int)
    case Leave(surface: Int)

  /**
   * The widget input of a press — the keysym through
   * `WidgetInput.fromKeySym` when there is one, else the evdev code through
   * the fixed `EvdevKeys` table (injected presses, no keymap yet).
   */
  def widgetInput(p: KeyEvent.Press): Option[WidgetInput] =
    if p.sym != 0 then WidgetInput.fromKeySym(KeySym(p.sym), p.utf32)
    else EvdevKeys.toInput(p.code, p.shift, p.capsLock)

  /** Every queued key event, oldest first (kind, surface, code, pressed, mods, sym, utf32 — strut_helpers.c); releases are dropped. */
  def drainKeys(onKey: KeyEvent => Unit): Unit =
    val e = stackalloc[CInt](7)
    while strut_key_next(e) != 0 do
      e(0) match
        case 0 => if e(3) != 0 then
            onKey(KeyEvent.Press(e(2), (e(4) & 1) != 0, (e(4) & 2) != 0, e(5), e(6), (e(4) & 4) != 0))
        case 1 => onKey(KeyEvent.Enter(e(1)))
        case _ => onKey(KeyEvent.Leave(e(1)))
