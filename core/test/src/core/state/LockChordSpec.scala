package core.state

import munit.FunSuite
import kyo.*
import core.input.*

/**
 * `Super+L` spawns the lock command (`swaylock -f -c 000000`).
 * Driven through [[InputHandler.handle]] so the chord goes through
 * `KeyboardHandler.keyPress`: on the translated keysym, then on the
 * `rawKeysym` fallback.
 */
class LockChordSpec extends FunSuite with StateHarness:

  private val kid       = KeyboardId("kbd-1")
  private val XKB_l     = 0x006c
  private val XKB_NoSym = 0x0000

  private def press(sym: Int, raw: Int, mods: Modifiers): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 46, 7L)

  private def spawns(effects: Chunk[ShellEffect]) =
    effects.toSeq.collect { case ShellEffect.SpawnProcess(args) => args }

  private def forwarded(effects: Chunk[ShellEffect]) =
    effects.toSeq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient])

  test("default lockCmd is swaylock -f -c 000000") {
    assertEquals(CompositorConfig.default.lockCmd, "swaylock -f -c 000000")
  }

  test("lockCmdFromEnv: COMPOSITOR_LOCK_CMD when present and non-empty, else the default") {
    assertEquals(CompositorConfig.lockCmdFromEnv(Some("swaylock -i /x.png")), "swaylock -i /x.png")
    assertEquals(CompositorConfig.lockCmdFromEnv(None), CompositorConfig.DefaultLockCmd)
    assertEquals(CompositorConfig.lockCmdFromEnv(Some("  ")), CompositorConfig.DefaultLockCmd)
  }

  List("translated" -> (XKB_l, XKB_l), "rawKeysym fallback" -> (XKB_NoSym, XKB_l)).foreach {
    case (how, (sym, raw)) =>
      test(s"Super+L ($how) spawns the lock command") {
        val (_, effects, _) = run(stateWithOutput)(InputHandler.handle(press(sym, raw, Modifiers.Super)))
        assertEquals(spawns(effects), Seq(List("sh", "-c", cfg.lockCmd)))
        assert(!forwarded(effects), effects)
        assert(!effects.contains(ShellEffect.ClearKeyboardFocus), effects)
      }
  }

  test("Super+L runs a configured lockCmd") {
    val custom = cfg.copy(lockCmd = "swaylock -c 102030")
    val (_, effects, handled) = EventHandler.run(custom, stateWithOutput)(
      KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_l), Modifiers.Super, Pressed)))
    assert(handled)
    assertEquals(spawns(effects), Seq(List("sh", "-c", "swaylock -c 102030")))
  }

  test("Super+L while already locked spawns nothing") {
    val s = run(stateWithOutput)(SessionLockHandler.lock)._1
    val (s1, effects, _) = run(s)(InputHandler.handle(press(XKB_l, XKB_l, Modifiers.Super)))
    assertEquals(spawns(effects), Seq.empty)
    assert(s1.locked)
  }

  test("default map: Super+L -> LockScreen, with a help entry") {
    assertEquals(KeyBindingMap.default.bindings.get(KeyBinding(Modifiers.Super, KeySym(XKB_l))), Some(LockScreen))
    val help = KeyBindingMap.default.help
    assert(help.exists(e => e.chord == "Super+L" && e.text == "Lock the screen"), help)
  }
