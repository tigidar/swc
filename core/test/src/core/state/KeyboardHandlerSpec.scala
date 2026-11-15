package core.state

import munit.ScalaCheckSuite
import kyo.*
import core.input.*

/**
 * Specification for the pure `KeyboardHandler`.
 *
 * Drives keyboard-device lifecycle (`KeyboardAdded` / `KeyboardRemoved`) and
 * key press / release through `InputHandler.handle` — the realistic runtime
 * path the compositor shell uses — and verifies the `CompositorState` changes
 * (`keyboards`, `activeKeyboard`) and emitted `ShellEffect`s
 * (`SetActiveKeyboard`, `ForwardKeyToClient`, plus bound-keysym actions routed
 * through `KeyActionHandler`).
 */
class KeyboardHandlerSpec extends ScalaCheckSuite:

  private val cfg = CompositorConfig.default
  private val kid  = KeyboardId("kbd-1")
  private val kid2 = KeyboardId("kbd-2")

  // XKB keysym constants — mirroring the values used by KeyBindingMap.default.
  private val XKB_Q:      KeySym = KeySym(0x0051)
  private val XKB_q:      KeySym = KeySym(0x0071)
  private val XKB_a:      KeySym = KeySym(0x0061)

  private def run[A](state: CompositorState)(pipeline: A < EventHandler.Effects)(using Frame) =
    EventHandler.run(cfg, state)(pipeline)

  // ── KeyboardAdded ──────────────────────────────────────────────────

  test("KeyboardAdded registers keyboard in state") {
    val (s, _, _) = run(CompositorState.empty)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid))
    )
    assert(s.keyboards.contains(kid), s"expected $kid in ${s.keyboards}")
  }

  test("KeyboardAdded first keyboard becomes activeKeyboard") {
    val (s, _, _) = run(CompositorState.empty)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid))
    )
    assertEquals(s.activeKeyboard, Some(kid))
  }

  test("KeyboardAdded second keyboard does not change activeKeyboard") {
    val (s1, _, _) = run(CompositorState.empty)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid))
    )
    val (s2, _, _) = run(s1)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid2))
    )
    assertEquals(s2.activeKeyboard, Some(kid))
    assert(s2.keyboards.contains(kid),  s"expected $kid in ${s2.keyboards}")
    assert(s2.keyboards.contains(kid2), s"expected $kid2 in ${s2.keyboards}")
  }

  test("KeyboardAdded emits SetActiveKeyboard for first keyboard") {
    val (_, effects, _) = run(CompositorState.empty)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid))
    )
    assert(
      effects.toSeq.contains(ShellEffect.SetActiveKeyboard(kid)),
      s"expected SetActiveKeyboard($kid) in ${effects.toSeq}"
    )
  }

  // ── KeyboardRemoved ────────────────────────────────────────────────

  test("KeyboardRemoved removes keyboard from state") {
    val (s1, _, _) = run(CompositorState.empty)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid))
    )
    val (s2, _, _) = run(s1)(
      InputHandler.handle(InputEvent.KeyboardRemoved(kid))
    )
    assert(s2.keyboards.isEmpty, s"expected empty, got ${s2.keyboards}")
  }

  test("KeyboardRemoved clears activeKeyboard when active keyboard removed") {
    val (s1, _, _) = run(CompositorState.empty)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid))
    )
    val (s2, _, _) = run(s1)(
      InputHandler.handle(InputEvent.KeyboardRemoved(kid))
    )
    assertEquals(s2.activeKeyboard, None)
  }

  test("KeyboardRemoved activeKeyboard falls back to next keyboard when active removed") {
    val (s1, _, _) = run(CompositorState.empty)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid))
    )
    val (s2, _, _) = run(s1)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid2))
    )
    val (s3, _, _) = run(s2)(
      InputHandler.handle(InputEvent.KeyboardRemoved(kid))
    )
    assertEquals(s3.activeKeyboard, Some(kid2))
  }

  // ── Hot-unplug ─────────────────────────────────────────────────────

  private def withKeyboards(ids: KeyboardId*): CompositorState =
    ids.foldLeft(CompositorState.empty)((s, id) => run(s)(InputHandler.handle(InputEvent.KeyboardAdded(id)))._1)

  test("KeyboardRemoved of the active keyboard emits SetActiveKeyboard for the one taking over") {
    val (s, effects, _) = run(withKeyboards(kid, kid2))(InputHandler.handle(InputEvent.KeyboardRemoved(kid)))
    assertEquals(s.keyboards, List(kid2))
    assertEquals(effects.toSeq, Seq(ShellEffect.SetActiveKeyboard(kid2)))
  }

  test("KeyboardRemoved of the last keyboard leaves no active keyboard and emits nothing") {
    val (s, effects, _) = run(withKeyboards(kid))(InputHandler.handle(InputEvent.KeyboardRemoved(kid)))
    assertEquals((s.keyboards, s.activeKeyboard), (List.empty[KeyboardId], Option.empty[KeyboardId]))
    assertEquals(effects.toSeq, Seq.empty)
  }

  test("KeyboardRemoved of an inactive keyboard keeps the active one and emits nothing") {
    val (s, effects, _) = run(withKeyboards(kid, kid2))(InputHandler.handle(InputEvent.KeyboardRemoved(kid2)))
    assertEquals((s.keyboards, s.activeKeyboard), (List(kid), Option(kid)))
    assertEquals(effects.toSeq, Seq.empty)
  }

  test("KeyboardRemoved of an unknown keyboard leaves the state unchanged") {
    val s0 = withKeyboards(kid, kid2)
    val (s, effects, _) = run(s0)(InputHandler.handle(InputEvent.KeyboardRemoved(KeyboardId("gone"))))
    assertEquals(s, s0)
    assertEquals(effects.toSeq, Seq.empty)
  }

  property("removing every keyboard in any order ends with none, the active one always a member") {
    import org.scalacheck.{Gen, Prop}
    val ids = (1 to 4).map(i => KeyboardId(s"kbd-$i"))
    Prop.forAll(Gen.pick(ids.size, ids)) { order =>
      val states = order.scanLeft(withKeyboards(ids*))((s, id) =>
        run(s)(InputHandler.handle(InputEvent.KeyboardRemoved(id)))._1)
      states.forall(s => s.activeKeyboard.forall(s.keyboards.contains) && s.activeKeyboard.isDefined == s.keyboards.nonEmpty) &&
        states.last.keyboards.isEmpty
    }
  }

  test("seatCapabilities drops the keyboard bit when no keyboard remains") {
    assertEquals(KeyboardHandler.seatCapabilities(hasKeyboard = true, virtualInput = false), 3)
    assertEquals(KeyboardHandler.seatCapabilities(hasKeyboard = false, virtualInput = false), 1)
    assertEquals(KeyboardHandler.seatCapabilities(hasKeyboard = false, virtualInput = true), 3)
  }

  // ── KeyRelease ─────────────────────────────────────────────────────

  test("KeyRelease emits ForwardKeyToClient with pressed=false") {
    val (_, effects, _) = run(CompositorState.empty)(
      InputHandler.handle(InputEvent.KeyRelease(kid, keycode = 42, time = 100L))
    )
    assert(
      effects.toSeq.contains(ShellEffect.ForwardKeyToClient(kid, 100L, 42, false)),
      s"expected ForwardKeyToClient($kid, 100, 42, false) in ${effects.toSeq}"
    )
  }

  // ── KeyPress ───────────────────────────────────────────────────────

  test("KeyPress with bound keysym emits matching ShellEffect and does not emit ForwardKeyToClient") {
    val (_, effects, _) = run(CompositorState.empty)(
      InputHandler.handle(
        InputEvent.KeyPress(
          keyboardId = kid,
          keysym     = XKB_Q,
          rawKeysym  = XKB_q,
          modifiers  = Modifiers.Super | Modifiers.Shift,
          keycode    = 24,
          time       = 0L
        )
      )
    )
    val seq = effects.toSeq
    assert(seq.contains(ShellEffect.TerminateDisplay), s"expected TerminateDisplay in $seq")
    assert(
      !seq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]),
      s"expected no ForwardKeyToClient in $seq"
    )
  }

  test("KeyPress with unbound keysym emits ForwardKeyToClient") {
    val (_, effects, _) = run(CompositorState.empty)(
      InputHandler.handle(
        InputEvent.KeyPress(
          keyboardId = kid,
          keysym     = XKB_a,
          rawKeysym  = XKB_a,
          modifiers  = Modifiers.None,
          keycode    = 38,
          time       = 123L
        )
      )
    )
    assert(
      effects.toSeq.contains(ShellEffect.ForwardKeyToClient(kid, 123L, 38, true)),
      s"expected ForwardKeyToClient($kid, 123, 38, true) in ${effects.toSeq}"
    )
  }

  test("KeyPress sets active keyboard via SetActiveKeyboard effect") {
    val (s1, _, _) = run(CompositorState.empty)(
      InputHandler.handle(InputEvent.KeyboardAdded(kid))
    )
    val (_, effects, _) = run(s1)(
      InputHandler.handle(
        InputEvent.KeyPress(
          keyboardId = kid,
          keysym     = XKB_a,
          rawKeysym  = XKB_a,
          modifiers  = Modifiers.None,
          keycode    = 38,
          time       = 0L
        )
      )
    )
    assert(
      effects.toSeq.contains(ShellEffect.SetActiveKeyboard(kid)),
      s"expected SetActiveKeyboard($kid) in ${effects.toSeq}"
    )
  }
