package core.input

/**
 * Virtual-terminal switch keys.
 *
 * xkb's default `pc` symbols map `Ctrl+Alt+F1..F12` to the keysyms
 * `XF86Switch_VT_1..12` (`0x1008FE01..0x1008FE0C`). Matching the translated
 * keysym, whatever modifiers are still reported, follows the keymap: a layout
 * without `srvrkeys` simply never produces these keysyms.
 */
object VtSwitch:

  private inline val XF86_Switch_VT_1  = 0x1008fe01
  private inline val XF86_Switch_VT_12 = 0x1008fe0c

  def action(keysym: KeySym): Option[SwitchVt] =
    val v = KeySym.value(keysym)
    if v >= XF86_Switch_VT_1 && v <= XF86_Switch_VT_12 then Some(SwitchVt(v - XF86_Switch_VT_1 + 1))
    else None
