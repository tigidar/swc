package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.geometry.{Rect, Vec2}
import core.windows.WindowId

/**
 * awesome `clientbuttons` — `Super+Button1` moves the window under
 * the cursor, `Super+Button3` resizes it from its bottom-right corner. The
 * press starts the grab and floats a tiled window in place; neither the
 * press nor its release reaches the client. Any other button event is
 * forwarded (`ShellEffect.ForwardPointerButton`).
 */
class MouseDragSpec extends FunSuite with StateHarness:

  import MouseBinding.{BtnLeft, BtnRight}

  private val geo = Rect(100, 50, 800, 600)

  private def mapOn(s: CompositorState, name: String) =
    val (s1, _, id) = run(s)(WindowHandler.createWindow(Some(name), None))
    (run(s1)(WindowHandler.mapWindow(id, out1, Some(name), None))._1, id)

  /** Two tiled windows a, b; b (mapped last) is focused. */
  private def two: (CompositorState, WindowId, WindowId) =
    val (s0, a) = mapOn(stateWithOutput, "a")
    val (s1, b) = mapOn(s0, "b")
    (s1, a, b)

  private def btn(id: WindowId, button: Int, pressed: Boolean, mods: Modifiers = Modifiers.Super,
                  cx: Double = 300.0, cy: Double = 200.0): InputEvent =
    InputEvent.PointerButton(button, pressed, 9L, cx, cy, Focus(id, Vec2(1.0, 1.0)), mods, Some(geo))

  private def win(s: CompositorState, id: WindowId) = s.activeWindowList.get(id).get

  private def forwarded(e: Chunk[ShellEffect]) =
    e.toSeq.collect { case f: ShellEffect.ForwardPointerButton => f }

  test("Super+left press over a window starts Moving from its geometry, not sent to the client") {
    val (s, a, _) = two
    val (s1, effects, _) = run(s)(InputHandler.handle(btn(a, BtnLeft, pressed = true)))
    assertEquals(s1.grabState, Some(GrabState.Moving(a, 300.0, 200.0, geo.x, geo.y)))
    assertEquals(s1.dragButton, Some(BtnLeft))
    assertEquals(forwarded(effects), Seq.empty)
  }

  test("Super+right press starts Resizing from the bottom-right edge, not sent to the client") {
    val (s, a, _) = two
    val (s1, effects, _) = run(s)(InputHandler.handle(btn(a, BtnRight, pressed = true)))
    assertEquals(s1.grabState, Some(GrabState.Resizing(a, 300.0, 200.0, geo.x, geo.y, geo.w, geo.h,
      GrabState.ResizeEdge.Bottom | GrabState.ResizeEdge.Right)))
    assertEquals(forwarded(effects), Seq.empty)
  }

  test("the drag focuses and raises the window") {
    val (s, a, _) = two
    val (s1, effects, _) = run(s)(InputHandler.handle(btn(a, BtnLeft, pressed = true)))
    assertEquals(s1.activeWorkspace.flatMap(_.focus.focused), Some(a))
    assert(effects.contains(ShellEffect.SetKeyboardFocus(a)), effects)
    assert(effects.contains(ShellEffect.RaiseWindow(a)), effects)
  }

  test("a tiled window becomes floating when the drag starts, the output retiles") {
    val (s, a, b) = two
    assert(!win(s, a).floating)
    val (s1, effects, _) = run(s)(InputHandler.handle(btn(a, BtnRight, pressed = true)))
    assert(win(s1, a).floating)
    assert(!win(s1, b).floating)
    assert(effects.contains(ShellEffect.RetileOutput(out1)), effects)
    // Floating windows are not arranged, so the shell leaves `a` where it is.
    assert(!core.layout.MasterStackLayout.tiled(s1.activeWindowList).contains(a))
  }

  test("an already floating window stays floating, no retile") {
    val (s, a, _) = two
    val s0 = s.updateOutput(out1)(_.updateActive(w => w.copy(windows = w.windows.add(win(s, a).copy(floating = true)))))
    val (s1, effects, _) = run(s0)(InputHandler.handle(btn(a, BtnLeft, pressed = true)))
    assert(win(s1, a).floating)
    assert(!effects.contains(ShellEffect.RetileOutput(out1)), effects)
  }

  test("motion during a Super-drag moves / resizes the window") {
    val (s, a, _) = two
    val (s1, _, _) = run(s)(InputHandler.handle(btn(a, BtnLeft, pressed = true)))
    val (_, e1, _) = run(s1)(InputHandler.handle(InputEvent.PointerMoved(340.0, 230.0, 10L, NoFocus)))
    assertEquals(e1.toSeq, Seq(ShellEffect.MoveWindow(a, geo.x + 40, geo.y + 30)))
    val (s2, _, _) = run(s)(InputHandler.handle(btn(a, BtnRight, pressed = true)))
    val (_, e2, _) = run(s2)(InputHandler.handle(InputEvent.PointerMoved(340.0, 230.0, 10L, NoFocus)))
    assertEquals(e2.toSeq, Seq(ShellEffect.ResizeWindow(a, geo.x, geo.y, geo.w + 40, geo.h + 30)))
  }

  test("the release ends the grab and is not sent to the client, even with Super already up") {
    val (s, a, _) = two
    val (s1, _, _) = run(s)(InputHandler.handle(btn(a, BtnLeft, pressed = true)))
    val (s2, effects, _) = run(s1)(InputHandler.handle(btn(a, BtnLeft, pressed = false, mods = Modifiers.None)))
    assertEquals(s2.grabState, None)
    assertEquals(s2.dragButton, None)
    assertEquals(forwarded(effects), Seq.empty)
  }

  test("Caps / Num Lock do not stop a Super-drag") {
    val (s, a, _) = two
    val (s1, _, _) = run(s)(InputHandler.handle(btn(a, BtnLeft, true, Modifiers.Super | Modifiers.LockMask)))
    assert(s1.grabState.isDefined)
  }

  test("a plain click is forwarded, focuses, and starts no grab") {
    val (s, a, _) = two
    val (s1, effects, _) = run(s)(InputHandler.handle(btn(a, BtnLeft, true, Modifiers.None)))
    assertEquals(s1.grabState, None)
    assertEquals(forwarded(effects), Seq(ShellEffect.ForwardPointerButton(9L, BtnLeft, true)))
    assert(effects.contains(ShellEffect.SetKeyboardFocus(a)), effects)
    assert(!win(s1, a).floating)
    val (_, e2, _) = run(s1)(InputHandler.handle(btn(a, BtnLeft, false, Modifiers.None)))
    assertEquals(forwarded(e2), Seq(ShellEffect.ForwardPointerButton(9L, BtnLeft, false)))
  }

  test("Super+middle press is forwarded, no grab") {
    val (s, a, _) = two
    val (s1, effects, _) = run(s)(InputHandler.handle(btn(a, 0x112, true)))
    assertEquals(s1.grabState, None)
    assertEquals(forwarded(effects), Seq(ShellEffect.ForwardPointerButton(9L, 0x112, true)))
  }

  test("Super+press over the background is forwarded, no grab") {
    val (s, _, _) = two
    val e = InputEvent.PointerButton(BtnLeft, true, 9L, 1.0, 1.0, NoFocus, Modifiers.Super, None)
    val (s1, effects, _) = run(s)(InputHandler.handle(e))
    assertEquals(s1.grabState, None)
    assertEquals(forwarded(effects), Seq(ShellEffect.ForwardPointerButton(9L, BtnLeft, true)))
  }

  test("a fullscreen or maximized window is not dragged") {
    val (s, a, _) = two
    List(win(s, a).copy(fullscreen = true), win(s, a).copy(maximized = Some(core.windows.Maximize.Both))).foreach { w =>
      val s0 = s.updateOutput(out1)(_.updateActive(ws => ws.copy(windows = ws.windows.add(w))))
      val (s1, effects, _) = run(s0)(InputHandler.handle(btn(a, BtnLeft, pressed = true)))
      assertEquals(s1.grabState, None)
      assertEquals(forwarded(effects).size, 1)
    }
  }

  test("a client-requested grab still forwards its release") {
    val (s, a, _) = two
    val s0 = s.copy(grabState = Some(GrabState.Moving(a, 0.0, 0.0, 0, 0)))
    val (s1, effects, _) = run(s0)(InputHandler.handle(btn(a, BtnLeft, false, Modifiers.None)))
    assertEquals(s1.grabState, None)
    assertEquals(forwarded(effects), Seq(ShellEffect.ForwardPointerButton(9L, BtnLeft, false)))
  }

  test("Super+S overlay has a MOUSE group listing both drags") {
    val superS = InputEvent.KeyPress(KeyboardId("kbd-1"), KeySym(0x0073), KeySym(0x0073), Modifiers.Super, 10, 7L)
    val (_, effects, _) = run(stateWithOutput)(KeyboardHandler.keyPress(superS.asInstanceOf[InputEvent.KeyPress]))
    val script = effects.toSeq.collectFirst { case ShellEffect.SpawnProcess(args) => args.last }.get
    val lines = HelpText.lines(KeyBindingMap.default.help ++ MouseBinding.help)
    assert(script == HelpText.render(KeyBindingMap.default.help ++ MouseBinding.help))
    val i = lines.indexOf("MOUSE")
    assert(i > 0, lines)
    assert(lines(i + 1).contains("Super+Left drag") && lines(i + 1).contains("Move window"), lines)
    assert(lines(i + 2).contains("Super+Right drag") && lines(i + 2).contains("Resize window"), lines)
  }
