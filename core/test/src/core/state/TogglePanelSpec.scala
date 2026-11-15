package core.state

import munit.FunSuite
import kyo.*
import core.input.*

/**
 * `Super+B` signals the strut panel with the bar convention
 * (`SIGUSR1` = toggle, waybar's contract): `pkill -USR1 -x strut`.
 */
class TogglePanelSpec extends FunSuite with StateHarness:

  private val XKB_b = 0x0062

  test("default map: Super+B -> TogglePanel, with a help entry") {
    assertEquals(KeyBindingMap.default.bindings.get(KeyBinding(Modifiers.Super, KeySym(XKB_b))), Some(TogglePanel))
    val help = KeyBindingMap.default.help
    assert(help.exists(e => e.group == "GENERAL" && e.chord == "Super+B" && e.text == "Toggle panel"), help)
  }

  test("perform(TogglePanel): spawns pkill -USR1 -x strut, key consumed, state unchanged") {
    val s0 = stateWithOutput
    val (s1, effects, handled) = run(s0)(KeyActionHandler.perform(TogglePanel))
    assert(handled)
    assertEquals(effects.toSeq, Seq(ShellEffect.SpawnProcess(List("pkill", "-USR1", "-x", "strut"))))
    assertEquals(s1, s0)
  }
