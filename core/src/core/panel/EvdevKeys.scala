package core.panel

import core.widget.WidgetInput

/**
 * Choice: `wl_keyboard.key` carries evdev keycodes; strut maps
 * them through this fixed US layout instead of linking xkbcommon (no new
 * native dependency for a settings popup). Shift is bit 0 of the
 * `wl_keyboard.modifiers` depressed mask and Caps Lock bit 1 of the locked
 * mask — the mod indices of every stock xkb keymap. A non-US layout types
 * as US here; xkbcommon is the refinement when that matters.
 */
object EvdevKeys:

  // linux/input-event-codes.h
  val Esc       = 1
  val Backspace = 14
  val Enter     = 28
  val KpEnter   = 96
  val Home      = 102
  val Up        = 103
  val Left      = 105
  val Right     = 106
  val End       = 107
  val Down      = 108

  private val Special: Map[Int, WidgetInput] = Map(
    Esc -> WidgetInput.Cancel, Backspace -> WidgetInput.Backspace, Enter -> WidgetInput.Submit,
    KpEnter -> WidgetInput.Submit, Home -> WidgetInput.Home, Up -> WidgetInput.Up, Left -> WidgetInput.Left,
    Right -> WidgetInput.Right, End -> WidgetInput.End, Down -> WidgetInput.Down
  )

  /** code -> (plain, shifted) for the printable keys of a US keyboard. */
  private val Printable: Map[Int, (Char, Char)] =
    def row(first: Int, plain: String, shifted: String) =
      plain.indices.map(i => (first + i) -> (plain(i), shifted(i)))
    (row(2, "1234567890-=", "!@#$%^&*()_+") ++
      row(16, "qwertyuiop[]", "QWERTYUIOP{}") ++
      row(30, "asdfghjkl;'`", "ASDFGHJKL:\"~") ++
      row(43, "\\zxcvbnm,./", "|ZXCVBNM<>?") ++
      Seq(57 -> (' ', ' '))).toMap

  /** A key press to widget input; `None` for modifiers and keys the popup has no use for. */
  def toInput(code: Int, shift: Boolean, capsLock: Boolean = false): Option[WidgetInput] =
    Special.get(code).orElse(Printable.get(code).map { (plain, shifted) =>
      val up = if plain.isLetter then shift != capsLock else shift
      WidgetInput.Character(if up then shifted else plain)
    })

  /** The key (and shift state) that types `ch`, the inverse of [[toInput]] for checks' `--type`. */
  def codeFor(ch: Char): Option[(Int, Boolean)] =
    Printable.collectFirst {
      case (code, (`ch`, _)) => (code, false)
      case (code, (_, `ch`)) => (code, true)
    }

  /** `strut --key <name>` spellings. */
  val Named: Map[String, Int] = Map(
    "escape" -> Esc, "backspace" -> Backspace, "return" -> Enter, "home" -> Home, "up" -> Up,
    "left" -> Left, "right" -> Right, "end" -> End, "down" -> Down
  )
