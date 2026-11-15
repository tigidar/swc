package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.output.OutputId

/**
 * `Super+Ctrl+J/K` focus the next/previous output in the spatial
 * order (`OutputOrder.spatial`), wrapping (awesome
 * `awful.screen.focus_relative(±1)`). Arrival is the same as `Super+F<n>`:
 * the cursor warps to the output centre and its focused window gets
 * keyboard focus. One output is a no-op that keeps focus. Driven through
 * [[InputHandler.handle]] so the chord goes through
 * `KeyboardHandler.keyPress`: on the translated keysym and on the
 * `rawKeysym` fallback (translated keysym unbound).
 */
class OutputRelativeFocusChordSpec extends FunSuite with StateHarness:

  private val kid      = KeyboardId("kbd-1")
  private val XKB_j    = 0x006a
  private val XKB_k    = 0x006b
  private val NoSymbol = 0x0000
  private val SupCtrl  = Modifiers.Super | Modifiers.Ctrl

  // Hotplug order differs from the spatial order: right, left, middle.
  private val right  = OutputId("DP-2")
  private val middle = OutputId("DP-1")
  private val left   = out1                              // HDMI-A-1 at 0,0

  private def press(sym: Int, raw: Int): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), SupCtrl, 44, 7L)

  private def chords(sym: Int) = List(
    "translated"         -> press(sym, sym),
    "rawKeysym fallback" -> press(NoSymbol, sym),
  )

  /** Three outputs side by side, hotplugged out of spatial order; `left` focused. */
  private def threeOutputs: CompositorState =
    val s = List((right, 3840), (middle, 1920)).foldLeft(stateWithOutput) { case (s, (id, x)) =>
      run(s)(OutputHandler.addOutput(id, 1920, 1080, x, 0))._1
    }
    run(s)(OutputHandler.focusOutputByIndex(s.outputOrder.indexOf(left)))._1

  private def mapOn(s: CompositorState, o: OutputId, name: String) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(name), None))
    (run(s1)(WindowHandler.mapWindow(id, o, Some(name), None))._1, id)

  private def drive(s: CompositorState, events: InputEvent*): CompositorState =
    events.foldLeft(s)((st, e) => run(st)(InputHandler.handle(e))._1)

  test("dispatch: Super+Ctrl+J => FocusOutputNext, Super+Ctrl+K => FocusOutputPrev") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_j), SupCtrl, Pressed)), FocusOutputNext: Action)
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_k), SupCtrl, Pressed)), FocusOutputPrev: Action)
  }

  test("fixture: hotplug order is not the spatial order") {
    assertEquals(threeOutputs.outputOrder, List(left, right, middle))
    assertEquals(threeOutputs.focusedOutput, Some(left))
  }

  chords(XKB_j).foreach { case (how, p) =>
    test(s"Super+Ctrl+J ($how) walks left -> middle -> right and wraps to left") {
      val s1 = drive(threeOutputs, p)
      assertEquals(s1.focusedOutput, Some(middle))
      val s2 = drive(s1, p)
      assertEquals(s2.focusedOutput, Some(right))
      assertEquals(drive(s2, p).focusedOutput, Some(left))
    }
  }

  chords(XKB_k).foreach { case (how, p) =>
    test(s"Super+Ctrl+K ($how) wraps left -> right, then walks right -> middle") {
      val s1 = drive(threeOutputs, p)
      assertEquals(s1.focusedOutput, Some(right))
      assertEquals(drive(s1, p).focusedOutput, Some(middle))
    }
  }

  (chords(XKB_j) ++ chords(XKB_k)).foreach { case (how, p) =>
    test(s"Super+Ctrl+J/K ($how) arrive like Super+F<n>: warp to centre, focus the window") {
      val (s0, w) = mapOn(threeOutputs, middle, "m")
      val s = run(s0)(OutputHandler.focusOutputByIndex(s0.outputOrder.indexOf(left)))._1
      // J from left reaches middle; K from right reaches middle.
      val start =
        if p.asInstanceOf[InputEvent.KeyPress].rawKeysym == KeySym(XKB_j) then s
        else run(s)(OutputHandler.focusOutputByIndex(s.outputOrder.indexOf(right)))._1
      val (s1, e1, _) = run(start)(InputHandler.handle(p))
      val (_, eF, _)  = run(start)(OutputHandler.focusOutputByIndex(start.outputOrder.indexOf(middle)))
      assertEquals(s1.focusedOutput, Some(middle))
      assertEquals(e1.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]), eF.toSeq)
      assert(e1.contains(ShellEffect.WarpCursor(1920 + 960, 540)), e1)
      assertEquals(s1.activeFocusModel.focused, Some(w))
      assert(!e1.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e1)
    }

    test(s"Super+Ctrl+J/K ($how) with one output: no effects, focus kept") {
      val (s0, w) = mapOn(stateWithOutput, out1, "w")
      val (s1, e1, _) = run(s0)(InputHandler.handle(p))
      assertEquals(s1.focusedOutput, Some(out1))
      assertEquals(s1.activeFocusModel.focused, Some(w))
      assertEquals(e1.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]), Seq.empty)
      assert(!e1.contains(ShellEffect.ClearKeyboardFocus), e1)
    }
  }

  test("no output: handled, no effects, state unchanged") {
    val (s1, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_j), SupCtrl, Pressed)))
    assert(handled)
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1, CompositorState.empty)
  }

  test("Super+F1..F5 keep the hotplug order (Decided)") {
    val s = drive(threeOutputs, InputEvent.KeyPress(kid, KeySym(0xffbf), KeySym(0xffbf), Modifiers.Super, 68, 7L)) // Super+F2
    assertEquals(s.focusedOutput, Some(right))
  }

  test("help: Super+Ctrl+J and Super+Ctrl+K have entries") {
    List(XKB_j, XKB_k).foreach { k =>
      assert(KeyBindingMap.default.helpBindings.exists(_._2.contains(KeyBinding(SupCtrl, KeySym(k)))), k.toHexString)
    }
  }
