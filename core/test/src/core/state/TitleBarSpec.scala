package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.geometry.Rect
import core.windows.{Decoration, Maximize, WindowId}

/**
 * Presses and motion over a server-side title bar ([[BarFocus]]).
 * The close button sends `xdg_toplevel.close`; a left press on the title
 * starts the Super-drag move grab; a double click toggles maximize; nothing
 * over a bar reaches the client.
 */
class TitleBarSpec extends FunSuite with StateHarness:

  import MouseBinding.{BtnLeft, BtnRight}
  import Decoration.Part

  private val geo = Rect(100, 84, 800, 600)

  private def mapOn(s: CompositorState, name: String) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(name), None))
    (run(s1)(WindowHandler.mapWindow(id, out1, Some(name), None))._1, id)

  private def two: (CompositorState, WindowId, WindowId) =
    val (s0, a) = mapOn(stateWithOutput, "a")
    val (s1, b) = mapOn(s0, "b")
    (s1, a, b)

  private def press(id: WindowId, part: Part, button: Int = BtnLeft, pressed: Boolean = true, time: Long = 1000L) =
    InputEvent.PointerButton(button, pressed, time, 300.0, 70.0, BarFocus(id, part), Modifiers.None, Some(geo))

  private def win(s: CompositorState, id: WindowId) = s.activeWindowList.get(id).get

  private def forwarded(e: Chunk[ShellEffect]) =
    e.toSeq.collect { case f: ShellEffect.ForwardPointerButton => f }

  test("a press on the close button sends close (never a kill), and is not forwarded"):
    val (s, a, _) = two
    val (s1, effects, _) = run(s)(InputHandler.handle(press(a, Part.Close)))
    assert(effects.contains(ShellEffect.CloseWindow(a)), effects)
    assertEquals(forwarded(effects), Seq.empty)
    assert(s1.activeWindowList.get(a).isDefined)

  test("its release is not forwarded either"):
    val (s, a, _) = two
    val (_, effects, _) = run(s)(InputHandler.handle(press(a, Part.Close, pressed = false)))
    assertEquals(forwarded(effects), Seq.empty)

  test("a left press on the title starts the same Moving grab as Super+drag, from the window geometry"):
    val (s, a, _) = two
    val (s1, effects, _) = run(s)(InputHandler.handle(press(a, Part.Title)))
    assertEquals(s1.grabState, Some(GrabState.Moving(a, 300.0, 70.0, geo.x, geo.y)))
    assertEquals(s1.dragButton, Some(BtnLeft))
    assert(win(s1, a).floating)
    assert(effects.contains(ShellEffect.SetKeyboardFocus(a)), effects)
    assert(effects.contains(ShellEffect.RaiseWindow(a)), effects)
    assertEquals(forwarded(effects), Seq.empty)

  test("motion during the bar drag moves the window by the cursor delta"):
    val (s, a, _) = two
    val (s1, _, _) = run(s)(InputHandler.handle(press(a, Part.Title)))
    val (_, effects, _) = run(s1)(InputHandler.handle(InputEvent.PointerMoved(350.0, 100.0, 1010L, NoFocus)))
    assert(effects.contains(ShellEffect.MoveWindow(a, geo.x + 50, geo.y + 30)), effects)

  test("the release ends the drag and is not forwarded"):
    val (s, a, _) = two
    val (s1, _, _) = run(s)(InputHandler.handle(press(a, Part.Title)))
    val (s2, effects, _) = run(s1)(InputHandler.handle(press(a, Part.Title, pressed = false, time = 1100L)))
    assertEquals(s2.grabState, None)
    assertEquals(s2.dragButton, None)
    assertEquals(forwarded(effects), Seq.empty)

  test("a right press on the title only focuses"):
    val (s, a, _) = two
    val (s1, effects, _) = run(s)(InputHandler.handle(press(a, Part.Title, button = BtnRight)))
    assertEquals(s1.grabState, None)
    assert(effects.contains(ShellEffect.SetKeyboardFocus(a)), effects)
    assertEquals(forwarded(effects), Seq.empty)

  private def clickRelease(s: CompositorState, a: WindowId, t: Long) =
    val (s1, _, _) = run(s)(InputHandler.handle(press(a, Part.Title, time = t)))
    run(s1)(InputHandler.handle(press(a, Part.Title, pressed = false, time = t + 10)))._1

  test("a double click on the title maximizes, a second one restores"):
    val (s, a, _) = two
    val s1 = clickRelease(s, a, 1000L)
    val (s2, effects, _) = run(s1)(InputHandler.handle(press(a, Part.Title, time = 1200L)))
    assertEquals(win(s2, a).maximized, Some(Maximize.Both))
    assert(effects.contains(ShellEffect.SetMaximized(a, true)), effects)
    assertEquals(s2.grabState, None)
    val s3 = run(s2)(InputHandler.handle(press(a, Part.Title, pressed = false, time = 1210L)))._1
    val s4 = clickRelease(s3, a, 5000L)
    val (s5, _, _) = run(s4)(InputHandler.handle(press(a, Part.Title, time = 5100L)))
    assertEquals(win(s5, a).maximized, None)

  test("two presses further apart than the double-click time are two drags"):
    val (s, a, _) = two
    val s1 = clickRelease(s, a, 1000L)
    val (s2, _, _) = run(s1)(InputHandler.handle(press(a, Part.Title, time = 1000L + PointerHandler.DoubleClickMs + 1)))
    assertEquals(win(s2, a).maximized, None)
    assert(s2.grabState.isDefined)

  test("presses on two different bars are no double click"):
    val (s, a, b) = two
    val s1 = clickRelease(s, a, 1000L)
    val (s2, _, _) = run(s1)(InputHandler.handle(press(b, Part.Title, time = 1100L)))
    assertEquals(win(s2, b).maximized, None)

  test("a maximized window's bar does not drag"):
    val (s, a, _) = two
    val (s0, _, _) = run(s)(WindowActions.setMaximized(a, Some(Maximize.Both)))
    val (s1, _, _) = run(s0)(InputHandler.handle(press(a, Part.Title, time = 9000L)))
    assertEquals(s1.grabState, None)

  test("moving onto a bar clears the client's pointer focus"):
    val (s, a, _) = two
    val s0 = s.copy(pointerFocus = Some(a))
    val (s1, effects, _) = run(s0)(InputHandler.handle(InputEvent.PointerMoved(300.0, 70.0, 5L, BarFocus(a, Part.Title))))
    assertEquals(s1.pointerFocus, None)
    assert(effects.contains(ShellEffect.ClearPointerFocus), effects)
    assert(!effects.exists { case _: ShellEffect.PointerMotion => true; case _ => false }, effects)
