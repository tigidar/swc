package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.output.OutputId

/**
 * `Super+O` moves the focused window to the next output in the
 * spatial order (`OutputOrder.spatial`), wrapping (awesome
 * `c:move_to_screen()`). The window lands on the target's active workspace,
 * keeps keyboard focus, and focus follows it: the target becomes the
 * focused output and the cursor warps to its centre. One output or no
 * focused window is a no-op that keeps focus. Driven through
 * [[InputHandler.handle]] so the chord goes through
 * `KeyboardHandler.keyPress`: on the translated keysym and on the
 * `rawKeysym` fallback (translated keysym unbound).
 */
class MoveToNextOutputChordSpec extends FunSuite with StateHarness:

  private val kid      = KeyboardId("kbd-1")
  private val XKB_o    = 0x006f
  private val NoSymbol = 0x0000

  // Hotplug order differs from the spatial order: right, left, middle.
  private val right  = OutputId("DP-2")
  private val middle = OutputId("DP-1")
  private val left   = out1                              // HDMI-A-1 at 0,0

  private def press(sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), Modifiers.Super, 32, 7L)

  private val chords = List(
    "translated"         -> press(XKB_o, XKB_o),
    "rawKeysym fallback" -> press(NoSymbol, XKB_o),
  )

  /** Three outputs side by side, hotplugged out of spatial order; `left` focused. */
  private def threeOutputs: CompositorState =
    val s = List((right, 3840), (middle, 1920)).foldLeft(stateWithOutput) { case (s, (id, x)) =>
      run(s)(OutputHandler.addOutput(id, 1920, 1080, x, 0))._1
    }
    focus(s, left)

  private def focus(s: CompositorState, o: OutputId): CompositorState =
    run(s)(OutputHandler.focusOutputByIndex(s.outputOrder.indexOf(o)))._1

  private def mapOn(s: CompositorState, o: OutputId, name: String) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(name), None))
    (run(s1)(WindowHandler.mapWindow(id, o, Some(name), None))._1, id)

  private def windowsOn(s: CompositorState, o: OutputId) =
    s.outputs(o).active.windows.ordered

  private def drive(s: CompositorState, e: InputEvent): (CompositorState, Chunk[ShellEffect]) =
    val (s1, effects, _) = run(s)(InputHandler.handle(e))
    (s1, effects)

  test("dispatch: Super+O => MoveToNextOutput") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_o), Modifiers.Super, Pressed)), MoveToNextOutput: Action)
  }

  chords.foreach { case (how, p) =>
    test(s"Super+O ($how) moves the window left -> middle, focus and cursor follow") {
      val (s0, w) = mapOn(threeOutputs, left, "w")
      val (s1, e1) = drive(s0, p)
      assertEquals(windowsOn(s1, left), Nil)
      assertEquals(windowsOn(s1, middle), List(w))
      assertEquals(s1.focusedOutput, Some(middle))
      assertEquals(s1.activeFocusModel.focused, Some(w))
      assert(e1.contains(ShellEffect.RetileOutput(left)), e1)
      assert(e1.contains(ShellEffect.RetileOutput(middle)), e1)
      assert(e1.contains(ShellEffect.WarpCursor(1920 + 960, 540)), e1)
      assert(e1.contains(ShellEffect.SetKeyboardFocus(w)), e1)
      assert(!e1.contains(ShellEffect.ClearKeyboardFocus), e1)
      assert(!e1.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e1)
    }

    test(s"Super+O ($how) walks left -> middle -> right and wraps to left") {
      val (s0, w) = mapOn(threeOutputs, left, "w")
      val (s1, _) = drive(s0, p)
      val (s2, _) = drive(s1, p)
      assertEquals(windowsOn(s2, right), List(w))
      assertEquals(s2.focusedOutput, Some(right))
      val (s3, e3) = drive(s2, p)
      assertEquals(windowsOn(s3, left), List(w))
      assertEquals(s3.focusedOutput, Some(left))
      assertEquals(s3.activeFocusModel.focused, Some(w))
      assert(e3.contains(ShellEffect.WarpCursor(960, 540)), e3)
    }

    test(s"Super+O ($how) lands on the target's active workspace") {
      val (s0, w) = mapOn(threeOutputs, left, "w")
      val onWs4 = focus(run(focus(s0, middle))(WorkspaceHandler.switchWorkspace(core.output.WorkspaceId(4)))._1, left)
      val (s1, _) = drive(onWs4, p)
      assertEquals(s1.outputs(middle).activeWorkspace, core.output.WorkspaceId(4))
      assertEquals(windowsOn(s1, middle), List(w))
      assertEquals(s1.activeFocusModel.focused, Some(w))
    }

    test(s"Super+O ($how) leaves the source's next window focused there") {
      val (s0, a) = mapOn(threeOutputs, left, "a")
      val (s1, b) = mapOn(s0, left, "b")
      val focusedBefore = s1.activeFocusModel.focused
      val (s2, _) = drive(s1, p)
      val moved = focusedBefore.get
      val stayed = if moved == a then b else a
      assertEquals(windowsOn(s2, left), List(stayed))
      assertEquals(s2.outputs(left).active.focus.focused, Some(stayed))
      assertEquals(s2.activeFocusModel.focused, Some(moved))
    }

    test(s"Super+O ($how) with one output: no effects, focus kept") {
      val (s0, w) = mapOn(stateWithOutput, out1, "w")
      val (s1, e1) = drive(s0, p)
      assertEquals(s1.focusedOutput, Some(out1))
      assertEquals(windowsOn(s1, out1), List(w))
      assertEquals(s1.activeFocusModel.focused, Some(w))
      assertEquals(e1.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]), Seq.empty)
    }

    test(s"Super+O ($how) with no focused window: no effects, output kept") {
      val (s1, e1) = drive(threeOutputs, p)
      assertEquals(s1.focusedOutput, Some(left))
      assertEquals(e1.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]), Seq.empty)
      assert(!e1.contains(ShellEffect.ClearKeyboardFocus), e1)
    }
  }

  test("no output: handled, no effects, state unchanged") {
    val (s1, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_o), Modifiers.Super, Pressed)))
    assert(handled)
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1, CompositorState.empty)
  }

  test("help: Super+O has an entry") {
    assert(KeyBindingMap.default.helpBindings.exists(_._2.contains(KeyBinding(Modifiers.Super, KeySym(XKB_o)))))
  }
