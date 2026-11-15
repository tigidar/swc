package core.state

import munit.FunSuite
import kyo.*
import core.input.*

/**
 * `Ctrl+Alt+F1..F12` switch virtual terminals.
 *
 * xkb's default `pc` symbols turn `Ctrl+Alt+Fn` into `XF86Switch_VT_n`
 * (`0x1008FE01..0x1008FE0C`), so the match is on the translated keysym with
 * whatever modifiers are still reported. The switch must win over the
 * launcher (which swallows keys) and must never reach the focused client.
 */
class VtSwitchSpec extends FunSuite:

  private val cfg = CompositorConfig.default
  private val kid = KeyboardId("kbd-1")
  private val CtrlAlt = Modifiers.Ctrl | Modifiers.Alt
  private val XKB_F1  = 0xffbe

  private def press(keysym: Int, raw: Int, mods: Modifiers, s: CompositorState = CompositorState.empty)(using Frame) =
    EventHandler.run(cfg, s)(InputHandler.handle(
      InputEvent.KeyPress(kid, KeySym(keysym), KeySym(raw), mods, 59, 1000L)
    ))

  private def forwarded(effs: Seq[ShellEffect]) =
    effs.exists { case _: ShellEffect.ForwardKeyToClient => true; case _ => false }

  test("VtSwitch.action: XF86Switch_VT_1..12 map to SwitchVt(1..12)") {
    (1 to 12).foreach(n => assertEquals(VtSwitch.action(KeySym(0x1008fe00 + n)), Some(SwitchVt(n))))
  }

  test("VtSwitch.action: neighbours of the range are not VT switches") {
    List(0x1008fe00, 0x1008fe0d, XKB_F1, 0x1008ff02).foreach(k => assertEquals(VtSwitch.action(KeySym(k)), None))
  }

  test("Ctrl+Alt+F1 (XF86Switch_VT_1) emits ChangeVt(1), not forwarded") {
    val (_, effs, _) = press(0x1008fe01, XKB_F1, CtrlAlt)
    assert(effs.contains(ShellEffect.ChangeVt(1)), effs)
    assert(!forwarded(effs), effs)
  }

  test("Ctrl+Alt+F12 (XF86Switch_VT_12) emits ChangeVt(12), not forwarded") {
    val (_, effs, _) = press(0x1008fe0c, XKB_F1 + 11, CtrlAlt)
    assert(effs.contains(ShellEffect.ChangeVt(12)), effs)
    assert(!forwarded(effs), effs)
  }

  test("any modifiers: the translated keysym alone decides") {
    List(Modifiers.None, CtrlAlt | Modifiers.Shift, Modifiers.Super | Modifiers.Caps).foreach { m =>
      val (_, effs, _) = press(0x1008fe02, XKB_F1 + 1, m)
      assert(effs.contains(ShellEffect.ChangeVt(2)), s"$m: $effs")
      assert(!forwarded(effs), s"$m: $effs")
    }
  }

  test("launcher open: the VT switch still fires, launcher state untouched") {
    val open = CompositorState.empty.copy(launcherText = Some("fo"))
    val (s, effs, _) = press(0x1008fe03, XKB_F1 + 2, CtrlAlt, open)
    assert(effs.contains(ShellEffect.ChangeVt(3)), effs)
    assert(!forwarded(effs), effs)
    assertEquals(s.launcherText, Some("fo"))
  }

  test("a VT switch keeps keyboard focus (no ClearKeyboardFocus)") {
    val (_, effs, _) = press(0x1008fe01, XKB_F1, CtrlAlt)
    assert(!effs.contains(ShellEffect.ClearKeyboardFocus), effs)
  }

  test("bare F1 is not a VT switch and is forwarded") {
    val (_, effs, _) = press(XKB_F1, XKB_F1, Modifiers.None)
    assert(!effs.exists { case _: ShellEffect.ChangeVt => true; case _ => false }, effs)
    assert(forwarded(effs), effs)
  }
