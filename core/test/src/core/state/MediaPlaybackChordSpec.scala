package core.state

import munit.FunSuite
import kyo.*
import core.input.*

/**
 * The XF86 playback keys (no modifier) spawn `playerctl`. Driven
 * through [[InputHandler.handle]] so each key goes through
 * `KeyboardHandler.keyPress`: on the translated keysym, then on the
 * `rawKeysym` fallback. Like volume, they still run while locked.
 */
class MediaPlaybackChordSpec extends FunSuite with StateHarness:

  private val kid      = KeyboardId("kbd-1")
  private val NoSymbol = 0x0000

  private val keys: List[(String, Int, List[String])] = List(
    ("XF86AudioPlay",  0x1008ff14, List("playerctl", "play-pause")),
    ("XF86AudioPause", 0x1008ff31, List("playerctl", "play-pause")),
    ("XF86AudioNext",  0x1008ff17, List("playerctl", "next")),
    ("XF86AudioPrev",  0x1008ff16, List("playerctl", "previous")),
    ("XF86AudioStop",  0x1008ff15, List("playerctl", "stop")))

  private def press(sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), Modifiers.None, 200, 7L)

  private def withWindow: CompositorState =
    val (s1, _, id) = run(stateWithOutput)(WindowHandler.createWindow(Some("a"), None))
    run(s1)(WindowHandler.mapWindow(id, out1, Some("a"), None))._1

  private def spawns(effects: Chunk[ShellEffect]) =
    effects.toSeq.collect { case ShellEffect.SpawnProcess(args) => args }

  for (name, sym, argv) <- keys do
    for (how, e) <- List("translated" -> press(sym, sym), "rawKeysym fallback" -> press(NoSymbol, sym)) do
      test(s"$name ($how) spawns ${argv.mkString(" ")}, key consumed, focus kept") {
        val s0 = withWindow
        val (s1, effects, _) = run(s0)(InputHandler.handle(e))
        assertEquals(spawns(effects), Seq(argv))
        assert(!effects.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), effects)
        assert(!effects.contains(ShellEffect.ClearKeyboardFocus), effects)
        assertEquals(s1.activeFocusModel.focused, s0.activeFocusModel.focused)
      }

    test(s"$name while locked still spawns ${argv.mkString(" ")}") {
      val s = run(stateWithOutput)(SessionLockHandler.lock)._1
      val (s1, effects, _) = run(s)(InputHandler.handle(press(sym, sym)))
      assertEquals(spawns(effects), Seq(argv))
      assert(!effects.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), effects)
      assert(s1.locked)
    }

  test("a playback key with Super held is not bound") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(0x1008ff14), Modifiers.Super, Pressed)),
      Passthrough: Action)
  }

  test("default map: help entries for the playback keys") {
    val help = KeyBindingMap.default.help
    List(
      "XF86AudioPlay / XF86AudioPause" -> "Play / pause",
      "XF86AudioNext"                  -> "Next track",
      "XF86AudioPrev"                  -> "Previous track",
      "XF86AudioStop"                  -> "Stop playback")
      .foreach((chord, text) =>
        assert(help.exists(e => e.group == "MEDIA KEYS" && e.chord == chord && e.text == text), s"$chord in $help"))
  }
