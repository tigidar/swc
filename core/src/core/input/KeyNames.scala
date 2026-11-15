package core.input

/**
 * Human-readable chord labels for the help overlay (`Super+Shift+H`).
 *
 * Modifier order is Super, Ctrl, Alt, Shift. Letters print upper-case
 * (bindings use the lower-case keysym). Keysyms not in the table print as hex.
 */
object KeyNames:

  private val named: Map[Int, String] = Map(
    0x0020 -> "Space",
    0xff09 -> "Tab",
    0xff0d -> "Return",
    0xff1b -> "Escape",
    0xff51 -> "Left",
    0xff52 -> "Up",
    0xff53 -> "Right",
    0xff54 -> "Down",
    0x1008ff02 -> "XF86MonBrightnessUp",
    0x1008ff03 -> "XF86MonBrightnessDown",
    0x1008ff05 -> "XF86KbdBrightnessUp",
    0x1008ff06 -> "XF86KbdBrightnessDown",
    0x1008ff11 -> "XF86AudioLowerVolume",
    0x1008ff12 -> "XF86AudioMute",
    0x1008ff13 -> "XF86AudioRaiseVolume",
    0x1008ff14 -> "XF86AudioPlay",
    0x1008ff15 -> "XF86AudioStop",
    0x1008ff16 -> "XF86AudioPrev",
    0x1008ff17 -> "XF86AudioNext",
    0x1008ff31 -> "XF86AudioPause",
    0x1008ffb2 -> "XF86AudioMicMute",
  )

  private val XKB_F1  = 0xffbe
  private val XKB_F12 = 0xffc9

  def keyName(k: KeySym): String =
    val v = KeySym.value(k)
    named.get(v) match
      case Some(n)                              => n
      case None if v >= XKB_F1 && v <= XKB_F12  => s"F${v - XKB_F1 + 1}"
      case None if v >= 0x0061 && v <= 0x007a   => v.toChar.toUpper.toString
      case None if v > 0x0020 && v < 0x007f     => v.toChar.toString
      case None                                 => f"0x$v%x"

  def label(b: KeyBinding): String =
    val mods = List(
      Modifiers.Super -> "Super",
      Modifiers.Ctrl  -> "Ctrl",
      Modifiers.Alt   -> "Alt",
      Modifiers.Shift -> "Shift",
    ).collect { case (m, n) if b.modifiers.has(m) => n }
    (mods :+ keyName(b.keysym)).mkString("+")
