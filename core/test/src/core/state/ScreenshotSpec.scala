package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.output.{Grim, OutputId}

/**
 * `Super+P` screenshots the focused output with `grim`. Driven
 * through [[InputHandler.handle]] so the chord goes through
 * `KeyboardHandler.keyPress`.
 */
class ScreenshotSpec extends FunSuite with StateHarness:

  private val kid   = KeyboardId("kbd-1")
  private val XKB_p = 0x0070

  private def press(sym: Int, raw: Int, mods: Modifiers): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 33, 7L)

  private def forwarded(effects: Chunk[ShellEffect]) =
    effects.toSeq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient])

  test("Grim.screenshot: mkdir + grim -o <output> into ~/Pictures/Screenshots, output name quoted") {
    assertEquals(
      Grim.screenshot(OutputId("HDMI-A-1")),
      List("sh", "-c",
        """mkdir -p "$HOME/Pictures/Screenshots" && grim -o 'HDMI-A-1' "$HOME/Pictures/Screenshots/$(date +%Y%m%d-%H%M%S)-"'HDMI-A-1'".png""""),
    )
  }

  test("Grim.screenshot: a name with a quote or shell syntax stays one literal word") {
    val script = Grim.screenshot(OutputId("a'b $(x)"))(2)
    assert(script.contains("""grim -o 'a'\''b $(x)' """), script)
    assert(script.endsWith("""-"'a'\''b $(x)'".png""""), script)
  }

  test("Super+P (translated p) spawns grim for the focused output") {
    val (_, effects, _) = run(stateWithOutput)(InputHandler.handle(press(XKB_p, XKB_p, Modifiers.Super)))
    assertEquals(effects.toSeq.filter(_.isInstanceOf[ShellEffect.SpawnProcess]),
      Seq(ShellEffect.SpawnProcess(Grim.screenshot(out1))))
    assert(!forwarded(effects), effects)
  }

  test("Super+P through the rawKeysym fallback (translated sym unbound)") {
    val (_, effects, _) = run(stateWithOutput)(InputHandler.handle(press(0x0050, XKB_p, Modifiers.Super)))
    assertEquals(effects.toSeq.filter(_.isInstanceOf[ShellEffect.SpawnProcess]),
      Seq(ShellEffect.SpawnProcess(Grim.screenshot(out1))))
    assert(!forwarded(effects), effects)
  }

  test("Super+P with no focused output: no effect, key consumed") {
    val (_, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_p), Modifiers.Super, Pressed)))
    assert(handled)
    assertEquals(effects.toSeq, Seq.empty)
  }

  test("default map: Super+P -> Screenshot, with a help entry") {
    assertEquals(KeyBindingMap.default.bindings.get(KeyBinding(Modifiers.Super, KeySym(XKB_p))), Some(Screenshot))
    val help = KeyBindingMap.default.help
    assert(help.exists(e => e.chord == "Super+P" && e.text == "Screenshot of the focused output"), help)
  }
