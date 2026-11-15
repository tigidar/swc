package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.layout.MasterStackLayout
import core.windows.WindowId

/**
 * `Super+N` minimizes the focused window (awesome `c.minimized =
 * true`); `Super+Ctrl+N` restores the most recently minimized window of the
 * focused output's active workspace and focuses it (awesome
 * `awful.client.restore`). A minimized window is not arranged, not shown and
 * not in the focus cycle. A client `set_minimized` request takes the same
 * path. Chords go through `KeyboardHandler.keyPress` on the translated
 * keysym and on the `rawKeysym` fallback.
 */
class MinimizeChordSpec extends FunSuite with StateHarness:

  private val kid     = KeyboardId("kbd-1")
  private val XKB_n   = 0x006e
  private val SupCtrl = Modifiers.Super | Modifiers.Ctrl

  private def key(mods: Modifiers, sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 10, 7L)

  // The fallback case: the layout translates the key to something unbound
  // (e.g. a non-US layout), the raw keysym is `n`.
  private val Unbound = 0x00f1 // 'ñ'

  private val minimizeChords: List[(String, InputEvent)] = List(
    "translated"         -> key(Modifiers.Super, XKB_n, XKB_n),
    "rawKeysym fallback" -> key(Modifiers.Super, Unbound, XKB_n),
  )
  private val restoreChords: List[(String, InputEvent)] = List(
    "translated"         -> key(SupCtrl, XKB_n, XKB_n),
    "rawKeysym fallback" -> key(SupCtrl, Unbound, XKB_n),
  )

  private def mapOn(s: CompositorState, name: String) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(name), None))
    (run(s1)(WindowHandler.mapWindow(id, out1, Some(name), None))._1, id)

  /** Three windows a, b, c; c (mapped last) is focused. */
  private def three: (CompositorState, WindowId, WindowId, WindowId) =
    val (s0, a) = mapOn(stateWithOutput, "a")
    val (s1, b) = mapOn(s0, "b")
    val (s2, c) = mapOn(s1, "c")
    (s2, a, b, c)

  private def minimized(s: CompositorState, id: WindowId): Boolean =
    s.activeWindowList.get(id).exists(_.minimized)

  private def withoutKeyboard(e: Chunk[ShellEffect]) =
    e.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard])

  test("dispatch: Super+N => Minimize, Super+Ctrl+N => RestoreMinimized") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_n), Modifiers.Super, Pressed)), Minimize: Action)
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_n), SupCtrl, Pressed)), RestoreMinimized: Action)
  }

  minimizeChords.foreach { case (how, press) =>
    test(s"Super+N ($how) minimizes the focused window: hidden, not tiled, focus moves on") {
      val (s0, a, b, c) = three
      assertEquals(s0.activeFocusModel.focused, Some(c))
      val (s1, e1, _) = run(s0)(InputHandler.handle(press))
      assert(minimized(s1, c))
      assert(s1.activeWindowList.get(c).exists(_.mapped), "minimized stays mapped")
      assert(e1.contains(ShellEffect.HideWindow(c)), e1)
      assert(e1.contains(ShellEffect.RetileOutput(out1)), e1)
      val next = s1.activeFocusModel.focused
      assert(next.exists(id => id == a || id == b), next)
      assertEquals(e1.toSeq.collect { case f: ShellEffect.SetKeyboardFocus => f }, Seq(ShellEffect.SetKeyboardFocus(next.get)))
      assert(!e1.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e1)
      val tiles = MasterStackLayout.arrange(s1.activeTilingConfig, s1.activeWindowList, s1.focused.get.usableArea)
      assertEquals(tiles.keySet, Set(a, b))
    }
  }

  test("Super+N on the only window clears focus; Super+N again is a no-op") {
    val (s0, w) = mapOn(stateWithOutput, "w")
    val (s1, e1, _) = run(s0)(InputHandler.handle(minimizeChords.head._2))
    assert(minimized(s1, w))
    assertEquals(s1.activeFocusModel.focused, None)
    assert(e1.contains(ShellEffect.ClearKeyboardFocus), e1)
    val (s2, e2, _) = run(s1)(InputHandler.handle(minimizeChords.head._2))
    assertEquals(s2, s1)
    assertEquals(withoutKeyboard(e2), Seq.empty)
  }

  test("minimized windows leave the focus cycle and the focus history") {
    val (s0, a, b, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(minimizeChords.head._2)) // c
    assert(!s1.activeFocusModel.history.contains(c))
    val seen = (1 to 4).scanLeft(s1) { (s, _) =>
      run(s)(InputHandler.handle(key(Modifiers.Super, 0x006a, 0x006a)))._1 // Super+J
    }.flatMap(_.activeFocusModel.focused).toSet
    assertEquals(seen, Set(a, b))
    val (s2, e2, _) = run(s1)(InputHandler.handle(key(Modifiers.Super, 0xff09, 0xff09))) // Super+Tab
    assert(!e2.contains(ShellEffect.SetKeyboardFocus(c)), e2)
    assertNotEquals(s2.activeFocusModel.focused, Some(c))
  }

  restoreChords.foreach { case (how, press) =>
    test(s"Super+Ctrl+N ($how) restores the most recently minimized window and focuses it") {
      val (s0, a, b, c) = three
      val (s1, _, _) = run(s0)(InputHandler.handle(minimizeChords.head._2)) // c
      val second = s1.activeFocusModel.focused.get
      val (s2, _, _) = run(s1)(InputHandler.handle(minimizeChords.head._2)) // second
      val (s3, e3, _) = run(s2)(InputHandler.handle(press))
      assert(!minimized(s3, second))
      assert(minimized(s3, c))
      assertEquals(s3.activeFocusModel.focused, Some(second))
      assert(e3.contains(ShellEffect.ShowWindow(second)), e3)
      assert(e3.contains(ShellEffect.RetileOutput(out1)), e3)
      assert(e3.contains(ShellEffect.SetKeyboardFocus(second)), e3)
      assert(!e3.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e3)
      val (s4, _, _) = run(s3)(InputHandler.handle(press))
      assert(!minimized(s4, c))
      assertEquals(s4.activeFocusModel.focused, Some(c))
      val tiles = MasterStackLayout.arrange(s4.activeTilingConfig, s4.activeWindowList, s4.focused.get.usableArea)
      assertEquals(tiles.keySet, Set(a, b, c))
    }
  }

  test("Super+Ctrl+N with nothing minimized: no-op, focus kept") {
    val (s0, _, _, c) = three
    val (s1, e1, _) = run(s0)(InputHandler.handle(restoreChords.head._2))
    assertEquals(s1.outputs, s0.outputs)
    assertEquals(withoutKeyboard(e1), Seq.empty)
    assertEquals(s1.activeFocusModel.focused, Some(c))
  }

  test("Super+Ctrl+N restores from the active workspace only") {
    val (s0, w) = mapOn(stateWithOutput, "w")
    val (s1, _, _) = run(s0)(InputHandler.handle(minimizeChords.head._2))
    val (s2, _, _) = run(s1)(WorkspaceHandler.switchWorkspace(core.output.WorkspaceId(2)))
    val (s3, e3, _) = run(s2)(InputHandler.handle(restoreChords.head._2))
    assertEquals(s3, s2)
    assertEquals(withoutKeyboard(e3), Seq.empty)
    // Back on workspace 1 the window is still minimized and is not shown.
    val (s4, e4, _) = run(s3)(WorkspaceHandler.switchWorkspace(core.output.WorkspaceId(1)))
    assert(minimized(s4, w))
    assert(!e4.contains(ShellEffect.ShowWindow(w)), e4)
    assert(!e4.contains(ShellEffect.SetKeyboardFocus(w)), e4)
  }

  test("a closed minimized window is not restored") {
    val (s0, a, _, c) = three
    val (s1, _, _) = run(s0)(InputHandler.handle(minimizeChords.head._2)) // c
    val (s2, _, _) = run(s1)(InputHandler.handle(InputEvent.WindowDestroyed(c)))
    val (s3, e3, _) = run(s2)(InputHandler.handle(restoreChords.head._2))
    assert(!e3.contains(ShellEffect.ShowWindow(c)), e3)
    assertEquals(s3.activeWorkspace.map(_.minimized), Some(Nil))
    assertNotEquals(s3.activeFocusModel.focused, Some(c))
    assert(s3.activeWindowList.get(a).isDefined)
  }

  test("client set_minimized request: same path, even for an unfocused window") {
    val (s0, a, _, c) = three
    val (s1, e1, _) = run(s0)(InputHandler.handle(InputEvent.RequestMinimize(a)))
    assert(minimized(s1, a))
    assert(e1.contains(ShellEffect.HideWindow(a)), e1)
    assert(e1.contains(ShellEffect.RetileOutput(out1)), e1)
    assertEquals(s1.activeFocusModel.focused, Some(c))
    assert(!e1.contains(ShellEffect.ClearKeyboardFocus), e1)
    val (s2, _, _) = run(s1)(InputHandler.handle(InputEvent.RequestMinimize(c)))
    assert(minimized(s2, c))
    assert(!s2.activeFocusModel.focused.contains(c))
    val (s3, _, _) = run(s2)(InputHandler.handle(restoreChords.head._2))
    assertEquals(s3.activeFocusModel.focused, Some(c))
  }

  test("an unmapped window that maps again comes back not minimized") {
    val (s0, w) = mapOn(stateWithOutput, "w")
    val (s1, _, _) = run(s0)(InputHandler.handle(minimizeChords.head._2))
    val (s2, _, _) = run(s1)(InputHandler.handle(InputEvent.WindowUnmapped(w)))
    val (s3, _, _) = run(s2)(WindowHandler.mapWindow(w, out1, Some("w"), None))
    assert(!minimized(s3, w))
    assertEquals(s3.activeFocusModel.focused, Some(w))
  }

  test("no output: handled, no effects, state unchanged") {
    List(Modifiers.Super, SupCtrl).foreach { mods =>
      val (s1, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_n), mods, Pressed)))
      assert(handled)
      assertEquals(effects.toSeq, Seq.empty)
      assertEquals(s1, CompositorState.empty)
    }
  }

  test("help: Super+N and Super+Ctrl+N have entries") {
    assertEquals(KeyBindingMap.default.help.count(_.chord == "Super+N"), 1)
    assertEquals(KeyBindingMap.default.help.count(_.chord == "Super+Ctrl+N"), 1)
  }
