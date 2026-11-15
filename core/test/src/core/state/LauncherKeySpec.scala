package core.state

import munit.FunSuite
import kyo.*
import core.input.*

/**
 * The key that opens the launcher must not also reach it.
 *
 * Drives [[InputHandler.handleKey]] — the path the shell's `onKeyboardKey`
 * takes — with a pure keysym → [[LauncherInput]] conversion standing in for
 * XKB's UTF-32 lookup.
 */
class LauncherKeySpec extends FunSuite with StateHarness:

  private val kid = KeyboardId("kbd-1")

  private val XKB_Return    = 0xff0d
  private val XKB_Escape    = 0xff1b
  private val XKB_BackSpace = 0xff08
  private val XKB_space     = 0x0020
  private val XKB_r         = 0x0072

  /** Latin-1 keysyms are their own code point; the rest have none here. */
  private def toInput(sym: Int): Option[LauncherInput] =
    LauncherInput.fromKeySym(KeySym(sym), if sym >= 0x20 && sym <= 0xff then sym else 0)

  private def press(sym: Int, mods: Modifiers = Modifiers.None): InputEvent.KeyPress =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(sym), mods, 0, 0L)

  private def key(state: CompositorState, e: InputEvent, c: CompositorConfig = cfg)(using Frame) =
    EventHandler.run(c, state)(InputHandler.handleKey(e, toInput(KeySym.value(e match
      case p: InputEvent.KeyPress => p.keysym
      case _                      => KeySym(0)
    ))))

  private def textUpdates(effects: Chunk[ShellEffect]) =
    effects.toSeq.collect { case u: ShellEffect.UpdateLauncherText => u }.toList

  // ── The trigger chord opens an empty launcher ──────────────────────

  test("Super+R opens the launcher empty: ShowLauncher, no UpdateLauncherText") {
    val (s, effects, _) = key(stateWithOutput, press(XKB_r, Modifiers.Super))
    assertEquals(s.launcherText, Some(""))
    assert(effects.toSeq.contains(ShellEffect.ShowLauncher), effects)
    assertEquals(textUpdates(effects), Nil)
  }

  test("Super+Space opens the launcher empty: ShowLauncher, no UpdateLauncherText") {
    val (s, effects, _) = key(stateWithOutput, press(XKB_space, Modifiers.Super))
    assertEquals(s.launcherText, Some(""))
    assert(effects.toSeq.contains(ShellEffect.ShowLauncher), effects)
    assertEquals(textUpdates(effects), Nil)
  }

  test("Super+Escape opens the launcher and it stays open") {
    val (s, effects, _) = key(stateWithOutput, press(XKB_Escape, Modifiers.Super))
    assertEquals(s.launcherText, Some(""))
    assert(effects.toSeq.contains(ShellEffect.ShowLauncher), effects)
    assert(!effects.toSeq.contains(ShellEffect.HideLauncher), effects)
  }

  // ── Keys after the launcher is open reach the text field ───────────

  test("a literal r typed after Super+R reaches the text field") {
    val (s1, _, _)       = key(stateWithOutput, press(XKB_r, Modifiers.Super))
    val (s2, effects, _) = key(s1, press(XKB_r))
    assertEquals(s2.launcherText, Some("r"))
    assertEquals(textUpdates(effects), List(ShellEffect.UpdateLauncherText("r")))
  }

  test("typing f, o, o after opening yields foo") {
    val (s1, _, _) = key(stateWithOutput, press(XKB_r, Modifiers.Super))
    val s = "foo".foldLeft(s1)((st, ch) => key(st, press(ch.toInt))._1)
    assertEquals(s.launcherText, Some("foo"))
  }

  test("an open launcher swallows the key: no ForwardKeyToClient") {
    val (_, effects, _) = key(stateWithOutput.copy(launcherText = Some("")), press(XKB_r))
    assert(!effects.toSeq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), effects)
  }

  // ── Escape, BackSpace, Return unchanged ────────────────────────────

  test("Escape cancels an open launcher") {
    val (s, effects, _) = key(stateWithOutput.copy(launcherText = Some("foo")), press(XKB_Escape))
    assertEquals(s.launcherText, None)
    assert(effects.toSeq.contains(ShellEffect.HideLauncher), effects)
  }

  test("BackSpace drops the last character") {
    val (s, effects, _) = key(stateWithOutput.copy(launcherText = Some("foo")), press(XKB_BackSpace))
    assertEquals(s.launcherText, Some("fo"))
    assertEquals(textUpdates(effects), List(ShellEffect.UpdateLauncherText("fo")))
  }

  test("Return submits: hides the launcher and spawns the text") {
    val (s, effects, _) = key(stateWithOutput.copy(launcherText = Some("foot")), press(XKB_Return))
    assertEquals(s.launcherText, None)
    assert(effects.toSeq.contains(ShellEffect.HideLauncher), effects)
    assert(effects.toSeq.contains(ShellEffect.SpawnProcess(List("sh", "-c", "foot"))), effects)
  }

  test("Super+R on an already-open launcher types r (bindings are swallowed while open)") {
    val (s, effects, _) = key(stateWithOutput.copy(launcherText = Some("foo")), press(XKB_r, Modifiers.Super))
    // Unchanged: KeyboardHandler swallows bindings while the
    // launcher is open, and the launcher was open before this event.
    assertEquals(s.launcherText, Some("foor"))
    assertEquals(textUpdates(effects), List(ShellEffect.UpdateLauncherText("foor")))
  }

  // ── Key releases never reach the launcher ──────────────────────────

  test("a key release does not reach the launcher") {
    val (s, effects, _) = key(stateWithOutput.copy(launcherText = Some("")), InputEvent.KeyRelease(kid, 0, 0L))
    assertEquals(s.launcherText, Some(""))
    assertEquals(textUpdates(effects), Nil)
  }

  // ── keysym → LauncherInput ─────────────────────────────────────────

  test("fromKeySym maps Return/Escape/BackSpace and printable code points") {
    assertEquals(LauncherInput.fromKeySym(KeySym(XKB_Return), 0x0d), Some(LauncherInput.Submit))
    assertEquals(LauncherInput.fromKeySym(KeySym(XKB_Escape), 0x1b), Some(LauncherInput.Cancel))
    assertEquals(LauncherInput.fromKeySym(KeySym(XKB_BackSpace), 0x08), Some(LauncherInput.Backspace))
    assertEquals(LauncherInput.fromKeySym(KeySym(XKB_r), 0x72), Some(LauncherInput.Character('r')))
    assertEquals(LauncherInput.fromKeySym(KeySym(0xffe1), 0), None) // Shift_L
  }
