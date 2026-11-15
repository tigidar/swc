package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.output.{OutputId, WorkspaceId}

/**
 * `Super+Shift+R` switches the focused output back to the workspace
 * it showed before (awesome `awful.tag.history.restore`); pressed again it
 * toggles. Every real switch — `Super+1..9`, `Super+Left/Right`,
 * `Super+Shift+R` — records the workspace it leaves, per output. Driven through
 * [[InputHandler.handle]] so the chord goes through `KeyboardHandler.keyPress`:
 * on the translated keysym and on the `rawKeysym` fallback (Shift makes xkb
 * translate to the uppercase `R`; the bound keysym is the lowercase `r`).
 */
class PreviousWorkspaceChordSpec extends FunSuite with StateHarness:

  private val kid      = KeyboardId("kbd-1")
  private val out2     = OutputId("DP-1")
  private val XKB_r    = 0x0072
  private val XKB_R    = 0x0052
  private val XKB_1    = 0x0031
  private val XKB_Left  = 0xff51
  private val XKB_Right = 0xff53
  private val XKB_Space  = 0x0020
  private val XKB_Escape = 0xff1b
  private val SupShift = Modifiers.Super | Modifiers.Shift

  private def key(sym: Int, raw: Int, mods: Modifiers): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 27, 7L)
  private def sup(sym: Int): InputEvent = key(sym, sym, Modifiers.Super)
  private def ws(i: Int): InputEvent    = sup(XKB_1 + i - 1)

  private def active(s: CompositorState, o: OutputId = out1)   = s.outputs(o).activeWorkspace
  private def previous(s: CompositorState, o: OutputId = out1) = s.outputs(o).previousWorkspace

  private def drive(s: CompositorState, events: InputEvent*): CompositorState =
    events.foldLeft(s)((st, e) => run(st)(InputHandler.handle(e))._1)

  private val chords = List(
    "translated"         -> key(XKB_r, XKB_r, SupShift),
    "rawKeysym fallback" -> key(XKB_R, XKB_r, SupShift),
  )

  test("dispatch: Super+Shift+R => PreviousWorkspace") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_r), SupShift, Pressed)), PreviousWorkspace: Action)
  }

  chords.foreach { case (how, p) =>
    test(s"Super+Shift+R ($how) returns to the previous workspace, and pressed again toggles") {
      val s = drive(stateWithOutput, ws(3))
      val (s1, e1, _) = run(s)(InputHandler.handle(p))
      assertEquals(active(s1), WorkspaceId(1))
      assert(e1.contains(ShellEffect.RetileOutput(out1)), e1)
      assert(!e1.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]), e1)
      assertEquals(s1.launcherText, None)
      val s2 = drive(s1, p)
      assertEquals(active(s2), WorkspaceId(3))
      assertEquals(active(drive(s2, p)), WorkspaceId(1))
    }

    test(s"Super+Shift+R ($how) with no previous workspace: no effects, focus kept") {
      val s0 = stateWithOutput
      val (s1, id) = { val (a, _, i) = run(s0)(WindowHandler.createWindow(Some("w"), None)); (a, i) }
      val s2 = run(s1)(WindowHandler.mapWindow(id, out1, Some("w"), None))._1
      val (s3, e3, _) = run(s2)(InputHandler.handle(p))
      assertEquals(active(s3), WorkspaceId(1))
      assertEquals(s3.activeFocusModel.focused, Some(id))
      assertEquals(e3.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]), Seq.empty)
      assert(!e3.contains(ShellEffect.ClearKeyboardFocus), e3)
    }
  }

  test("Super+1..9 records the workspace it leaves") {
    val s = drive(stateWithOutput, ws(4), ws(7))
    assertEquals(previous(s), Some(WorkspaceId(4)))
    assertEquals(active(drive(s, chords.head._2)), WorkspaceId(4))
  }

  test("Super+Left/Right record the workspace they leave") {
    val s1 = drive(stateWithOutput, sup(XKB_Right))
    assertEquals((active(s1), previous(s1)), (WorkspaceId(2), Some(WorkspaceId(1))))
    val s2 = drive(s1, sup(XKB_Right), sup(XKB_Left))
    assertEquals((active(s2), previous(s2)), (WorkspaceId(2), Some(WorkspaceId(3))))
  }

  test("a switch to the already active workspace does not update the memory") {
    val s = drive(stateWithOutput, ws(5), ws(5))
    assertEquals(previous(s), Some(WorkspaceId(1)))
    assertEquals(active(drive(s, chords.head._2)), WorkspaceId(1))
  }

  test("the memory is per output: Super+Shift+R acts on the focused output only") {
    val s0 = run(stateWithOutput)(OutputHandler.addOutput(out2, 1920, 1080, 1920, 0))._1
    val s1 = drive(s0, ws(2))                                     // out1: 1 -> 2
    val s2 = run(s1)(OutputHandler.focusOutputByIndex(s1.outputOrder.indexOf(out2)))._1
    val s3 = drive(s2, ws(6))                                     // out2: 1 -> 6
    assertEquals(previous(s3, out1), Some(WorkspaceId(1)))
    assertEquals(previous(s3, out2), Some(WorkspaceId(1)))
    val s4 = drive(s3, chords.head._2)
    assertEquals(active(s4, out2), WorkspaceId(1))
    assertEquals(active(s4, out1), WorkspaceId(2))
  }

  test("Super+R, Super+Space, Super+Escape still open the launcher; Super+Shift+R does not") {
    List(XKB_r, XKB_Space, XKB_Escape).foreach { k =>
      val s1 = drive(stateWithOutput, sup(k))
      assertEquals(s1.launcherText, Some(""), s"keysym 0x${k.toHexString}")
    }
    chords.foreach { case (how, p) =>
      assertEquals(drive(stateWithOutput, ws(2), p).launcherText, None, how)
    }
  }

  test("no output: handled, no effects, state unchanged") {
    val (s1, effects, handled) = run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_r), SupShift, Pressed)))
    assert(handled)
    assertEquals(effects.toSeq, Seq.empty)
    assertEquals(s1, CompositorState.empty)
  }

  test("help: Super+Shift+R has an entry") {
    assert(KeyBindingMap.default.helpBindings.exists(_._2.contains(KeyBinding(SupShift, KeySym(XKB_r)))))
  }
