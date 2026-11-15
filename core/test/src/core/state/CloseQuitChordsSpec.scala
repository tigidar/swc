package core.state

import munit.FunSuite
import kyo.*
import core.input.*

/**
 * awesome's close/quit chords, driven through
 * [[InputHandler.handle]] so a Shift chord matches via the `rawKeysym`
 * fallback in `KeyboardHandler.keyPress` (translated sym is upper-case).
 */
class CloseQuitChordsSpec extends FunSuite with StateHarness:

  private val kid = KeyboardId("kbd-1")

  private val XKB_C      = 0x0043
  private val XKB_c      = 0x0063
  private val XKB_Q      = 0x0051
  private val XKB_q      = 0x0071
  private val XKB_Escape = 0xff1b

  private def press(sym: Int, raw: Int, mods: Modifiers): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 24, 7L)

  private val superShift = Modifiers.Super | Modifiers.Shift

  /** One output with a mapped, focused window. */
  private def withWindow(using Frame) =
    val (s1, _, id) = run(stateWithOutput)(WindowHandler.createWindow(Some("w"), None))
    val (s2, _, _)  = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    (s2, id)

  private def forwarded(effects: Chunk[ShellEffect]) =
    effects.toSeq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient])

  test("Super+Shift+C (translated C, raw c) closes the focused window") {
    val (s, id) = withWindow
    val (_, effects, _) = run(s)(InputHandler.handle(press(XKB_C, XKB_c, superShift)))
    assert(effects.toSeq.contains(ShellEffect.CloseWindow(id)), effects)
    assert(!forwarded(effects), effects)
  }

  test("Super+Shift+Q (translated Q, raw q) exits the compositor") {
    val (_, effects, _) = run(stateWithOutput)(InputHandler.handle(press(XKB_Q, XKB_q, superShift)))
    assert(effects.toSeq.contains(ShellEffect.TerminateDisplay), effects)
    assert(!forwarded(effects), effects)
  }

  test("Super+Q is unbound: forwarded to the client, no close") {
    val (s, id) = withWindow
    val (_, effects, _) = run(s)(InputHandler.handle(press(XKB_q, XKB_q, Modifiers.Super)))
    assert(effects.toSeq.contains(ShellEffect.ForwardKeyToClient(kid, 7L, 24, true)), effects)
    assert(!effects.toSeq.contains(ShellEffect.CloseWindow(id)), effects)
    assert(!effects.toSeq.contains(ShellEffect.TerminateDisplay), effects)
  }

  test("Super+Escape opens the launcher, does not exit") {
    val (s, effects, _) = run(stateWithOutput)(InputHandler.handle(press(XKB_Escape, XKB_Escape, Modifiers.Super)))
    assertEquals(s.launcherText, Some(""))
    assert(effects.toSeq.contains(ShellEffect.ShowLauncher), effects)
    assert(!effects.toSeq.contains(ShellEffect.TerminateDisplay), effects)
    assert(!forwarded(effects), effects)
  }

  test("default map: the exit chord is Super+Shift+Q only") {
    val exits = KeyBindingMap.default.bindings.collect { case (k, ExitCompositor) => k }.toSet
    assertEquals(exits, Set(KeyBinding(superShift, KeySym(XKB_q))))
  }

  test("default map: help lists Super+Shift+C, Super+Shift+Q and Super+Escape with the launcher") {
    val help = KeyBindingMap.default.help
    assert(help.exists(e => e.chord == "Super+Shift+C" && e.text == "Close window"), help)
    assert(help.exists(e => e.chord == "Super+Shift+Q" && e.text == "Exit compositor"), help)
    assert(help.exists(e => e.chord == "Super+Space / Super+R / Super+Escape" && e.text == "Run launcher"), help)
    assert(!help.exists(_.chord == "Super+Q"), help)
  }
