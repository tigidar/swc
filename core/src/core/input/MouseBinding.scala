package core.input

/**
 * Pointer chords on a window, as in awesome's `clientbuttons`:
 * `Super+Button1` moves the window, `Super+Button3` resizes it from its
 * bottom-right corner. Not keysyms, so not in [[KeyBindingMap]]; the
 * `Super+S` overlay lists them from `help`.
 */
object MouseBinding:

  /** linux/input-event-codes.h */
  inline val BtnLeft  = 0x110
  inline val BtnRight = 0x111

  /** The modifier that turns a press on a window into a move / resize. */
  val DragModifier: Modifiers = Modifiers.Super

  val help: Vector[HelpEntry] = Vector(
    HelpEntry("MOUSE", "Super+Left drag", "Move window (makes it floating)"),
    HelpEntry("MOUSE", "Super+Right drag", "Resize window (makes it floating)"),
  )
