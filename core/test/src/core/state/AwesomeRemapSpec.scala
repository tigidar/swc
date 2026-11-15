package core.state

import munit.FunSuite
import kyo.*
import core.input.*

/**
 * The existing chords remapped to awesome 4.3 (floating, master
 * width/count), driven through [[InputHandler.handle]] so each chord goes
 * through `KeyboardHandler.keyPress`: once matched on the translated keysym,
 * once on the `rawKeysym` fallback (translated sym upper-case or unbound).
 */
class AwesomeRemapSpec extends FunSuite with StateHarness:

  private val kid = KeyboardId("kbd-1")

  private val XKB_space = 0x0020
  private val XKB_H     = 0x0048
  private val XKB_h     = 0x0068
  private val XKB_L     = 0x004c
  private val XKB_l     = 0x006c
  private val XKB_NoSym = 0x0000

  private val superShift = Modifiers.Super | Modifiers.Shift
  private val superCtrl  = Modifiers.Super | Modifiers.Ctrl

  private def press(sym: Int, raw: Int, mods: Modifiers): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 24, 7L)

  /** One output with a mapped, focused window. */
  private def withWindow(using Frame) =
    val (s1, _, id) = run(stateWithOutput)(WindowHandler.createWindow(Some("w"), None))
    val (s2, _, _)  = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))
    (s2, id)

  private def forwarded(effects: Chunk[ShellEffect]) =
    effects.toSeq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient])

  private def ratio(s: CompositorState) = s.activeTilingConfig.masterRatio
  private def count(s: CompositorState) = s.activeTilingConfig.masterCount

  /** (label, translated keysym, raw keysym) — direct match, then raw fallback. */
  private def both(sym: Int, fallbackSym: Int, raw: Int) =
    List("translated" -> (sym, raw), "rawKeysym fallback" -> (fallbackSym, raw))

  // ── Floating: Super+Ctrl+Space ────────────────────────────────────

  both(XKB_space, XKB_NoSym, XKB_space).foreach { case (how, (sym, raw)) =>
    test(s"Super+Ctrl+Space ($how) toggles floating") {
      val (s, id) = withWindow
      val (s1, effects, _) = run(s)(InputHandler.handle(press(sym, raw, superCtrl)))
      assert(s1.outputs(out1).active.windows.get(id).get.floating, s1)
      assert(!forwarded(effects), effects)
    }
  }

  // Super+Shift+Space no longer toggles floating; it is bound to the next layout.
  test("Super+Shift+Space leaves floating unchanged") {
    val (s, id) = withWindow
    val (s1, _, _) = run(s)(InputHandler.handle(press(XKB_space, XKB_space, superShift)))
    assert(!s1.outputs(out1).active.windows.get(id).get.floating, s1)
  }

  // ── Master count: Super+Shift+H more, Super+Shift+L fewer ─────────

  test("Super+Shift+H (translated H, raw h) increases the master count") {
    val (s, _) = withWindow
    val (s1, effects, _) = run(s)(InputHandler.handle(press(XKB_H, XKB_h, superShift)))
    assertEquals(count(s1), count(s) + 1)
    assert(!forwarded(effects), effects)
  }

  test("Super+Shift+L (translated L, raw l) decreases the master count") {
    val (s, _) = withWindow
    val (s1, _, _) = run(s)(InputHandler.handle(press(XKB_H, XKB_h, superShift)))
    val (s2, effects, _) = run(s1)(InputHandler.handle(press(XKB_L, XKB_l, superShift)))
    assertEquals(count(s2), count(s))
    assert(!forwarded(effects), effects)
  }

  test("Super+Shift+h / Super+Shift+l also match on the translated keysym") {
    val (s, _) = withWindow
    val (s1, _, _) = run(s)(InputHandler.handle(press(XKB_h, XKB_h, superShift)))
    assertEquals(count(s1), count(s) + 1)
    val (s2, _, _) = run(s1)(InputHandler.handle(press(XKB_l, XKB_l, superShift)))
    assertEquals(count(s2), count(s))
  }

  // ── Master width: Super+H, Super+Ctrl+H, Super+Ctrl+L ─────────────

  both(XKB_h, XKB_NoSym, XKB_h).foreach { case (how, (sym, raw)) =>
    test(s"Super+H ($how) decreases the master ratio") {
      val (s, _) = withWindow
      val (s1, effects, _) = run(s)(InputHandler.handle(press(sym, raw, Modifiers.Super)))
      assertEqualsDouble(ratio(s1), ratio(s) - 0.05, 1e-9)
      assert(!forwarded(effects), effects)
    }
    test(s"Super+Ctrl+H ($how) decreases the master ratio") {
      val (s, _) = withWindow
      val (s1, effects, _) = run(s)(InputHandler.handle(press(sym, raw, superCtrl)))
      assertEqualsDouble(ratio(s1), ratio(s) - 0.05, 1e-9)
      assert(!forwarded(effects), effects)
    }
  }

  both(XKB_l, XKB_NoSym, XKB_l).foreach { case (how, (sym, raw)) =>
    test(s"Super+Ctrl+L ($how) increases the master ratio") {
      val (s, _) = withWindow
      val (s1, effects, _) = run(s)(InputHandler.handle(press(sym, raw, superCtrl)))
      assertEqualsDouble(ratio(s1), ratio(s) + 0.05, 1e-9)
      assert(!forwarded(effects), effects)
    }
  }

  test("Super+L no longer changes the master ratio (it locks)") {
    val (s, _) = withWindow
    val (s1, _, _) = run(s)(InputHandler.handle(press(XKB_l, XKB_l, Modifiers.Super)))
    assertEqualsDouble(ratio(s1), ratio(s), 1e-9)
  }

  // ── Unchanged chords ──────────────────────────────────────────────

  test("Super+Space and Super+R still open the launcher") {
    List(XKB_space, 0x0072).foreach { k =>
      val (s1, effects, _) = run(stateWithOutput)(InputHandler.handle(press(k, k, Modifiers.Super)))
      assertEquals(s1.launcherText, Some(""))
      assert(effects.toSeq.contains(ShellEffect.ShowLauncher), effects)
    }
  }

  test("Super+F and Super+F11 still toggle fullscreen") {
    List(0x0066, 0xffc8).foreach { k =>
      val (s, id) = withWindow
      val (s1, _, _) = run(s)(InputHandler.handle(press(k, k, Modifiers.Super)))
      assert(s1.outputs(out1).active.windows.get(id).get.fullscreen, s1)
    }
  }

  // ── Help overlay ──────────────────────────────────────────────────

  test("help lists every new or changed chord") {
    val help = KeyBindingMap.default.help.map(e => e.chord -> e.text).toSet
    List(
      "Super+Ctrl+Space"      -> "Toggle floating",
      "Super+H / Super+Ctrl+H" -> "Master width -",
      "Super+Ctrl+L"          -> "Master width +",
      "Super+Shift+H"         -> "More master windows",
      "Super+Shift+L"         -> "Fewer master windows",
    ).foreach(e => assert(help(e), s"$e not in $help"))
    assert(!help.exists(e => e._1 == "Super+Shift+Space" && e._2 == "Toggle floating"), help)
  }
