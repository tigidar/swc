package core.widget

import core.input.KeySym

/**
 * Keyboard input for every widget — the superset of the old
 * `LauncherInput` (kept as an alias in `core.input`) plus cursor movement.
 */
enum WidgetInput:
  case Character(ch: Char)
  case Backspace
  case Delete   // Forward delete; the launcher and strut popup ignore it
  case Submit   // Enter
  case Cancel   // Escape
  case Up       // Chat transcript scroll; the launcher ignores it
  case Down
  case Left
  case Right
  case Home
  case End

object WidgetInput:

  private inline val XKB_Return    = 0xff0d
  private inline val XKB_Escape    = 0xff1b
  private inline val XKB_BackSpace = 0xff08
  private inline val XKB_Delete    = 0xffff
  private inline val XKB_Home      = 0xff50
  private inline val XKB_Left      = 0xff51
  private inline val XKB_Up        = 0xff52
  private inline val XKB_Right     = 0xff53
  private inline val XKB_Down      = 0xff54
  private inline val XKB_End       = 0xff57

  /**
   * Map a keysym to widget input. `utf32` is the keysym's Unicode code
   * point (0 when it has none); the shell computes it through XKB, the only
   * part of the conversion that needs FFI.
   */
  def fromKeySym(sym: KeySym, utf32: Int): Option[WidgetInput] =
    KeySym.value(sym) match
      case XKB_Return    => Some(Submit)
      case XKB_Escape    => Some(Cancel)
      case XKB_BackSpace => Some(Backspace)
      case XKB_Delete    => Some(Delete)
      case XKB_Up        => Some(Up)
      case XKB_Down      => Some(Down)
      case XKB_Left      => Some(Left)
      case XKB_Right     => Some(Right)
      case XKB_Home      => Some(Home)
      case XKB_End       => Some(End)
      case _ if utf32 > 0 && utf32 < 0x110000 => Some(Character(utf32.toChar))
      case _             => None

/**
 * A one-line text field: buffer plus cursor (`0..buffer.length`). Editing
 * inputs act at the cursor; Submit/Cancel/Up/Down belong to the owner and
 * leave the field unchanged.
 */
final case class TextField(buffer: String, cursor: Int):

  def handle(input: WidgetInput): TextField = input match
    case WidgetInput.Character(ch) =>
      TextField(buffer.take(cursor) + ch + buffer.drop(cursor), cursor + 1)
    case WidgetInput.Backspace =>
      if cursor == 0 then this
      else TextField(buffer.take(cursor - 1) + buffer.drop(cursor), cursor - 1)
    case WidgetInput.Left  => copy(cursor = math.max(0, cursor - 1))
    case WidgetInput.Right => copy(cursor = math.min(buffer.length, cursor + 1))
    case WidgetInput.Home  => copy(cursor = 0)
    case WidgetInput.End   => copy(cursor = buffer.length)
    case WidgetInput.Submit | WidgetInput.Cancel | WidgetInput.Up | WidgetInput.Down | WidgetInput.Delete => this

object TextField:
  val empty: TextField = TextField("", 0)

  /** `text` with the cursor after its last character (how the launcher edits). */
  def atEnd(text: String): TextField = TextField(text, text.length)
