package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.output.OutputId

class LauncherSpec extends FunSuite:

  private val cfg = CompositorConfig.default
  private val out1 = OutputId("HDMI-A-1")

  private def stateWithOutput: CompositorState =
    val (s, _, _) = EventHandler.run(cfg, CompositorState.empty)(
      OutputHandler.addOutput(out1, 1920, 1080, 0, 0)
    )
    s

  private def run[A](state: CompositorState)(pipeline: A < EventHandler.Effects)(using Frame) =
    EventHandler.run(cfg, state)(pipeline)

  // ── Open / close ───────────────────────────────────────────────────

  test("openLauncher sets launcherText to Some empty string") {
    val s0 = stateWithOutput
    val (s1, effects, _) = run(s0)(LauncherHandler.openLauncher)
    assertEquals(s1.launcherText, Some(""))
    assert(effects.toSeq.contains(ShellEffect.ShowLauncher))
  }

  test("openLauncher toggles off when already open") {
    val s0 = stateWithOutput.copy(launcherText = Some("foo"))
    val (s1, effects, _) = run(s0)(LauncherHandler.openLauncher)
    assertEquals(s1.launcherText, None)
    assert(effects.toSeq.contains(ShellEffect.HideLauncher))
  }

  test("closeLauncher clears launcherText") {
    val s0 = stateWithOutput.copy(launcherText = Some("bar"))
    val (s1, effects, _) = run(s0)(LauncherHandler.closeLauncher)
    assertEquals(s1.launcherText, None)
    assert(effects.toSeq.contains(ShellEffect.HideLauncher))
  }

  // ── Character input ────────────────────────────────────────────────

  test("typing characters appends to launcherText") {
    val s0 = stateWithOutput.copy(launcherText = Some(""))
    val (s1, effects1, handled1) = run(s0)(LauncherHandler.handleInput(LauncherInput.Character('f')))
    assertEquals(s1.launcherText, Some("f"))
    assertEquals(handled1, true)
    assert(effects1.toSeq.contains(ShellEffect.UpdateLauncherText("f")))

    val (s2, effects2, _) = run(s1)(LauncherHandler.handleInput(LauncherInput.Character('o')))
    assertEquals(s2.launcherText, Some("fo"))
    assert(effects2.toSeq.contains(ShellEffect.UpdateLauncherText("fo")))
  }

  test("typing 'firefox' produces correct state and effects") {
    var state = stateWithOutput.copy(launcherText = Some(""))
    for ch <- "firefox" do
      val (s, _, _) = run(state)(LauncherHandler.handleInput(LauncherInput.Character(ch)))
      state = s
    assertEquals(state.launcherText, Some("firefox"))
  }

  // ── Backspace ──────────────────────────────────────────────────────

  test("backspace removes last character") {
    val s0 = stateWithOutput.copy(launcherText = Some("foo"))
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Backspace))
    assertEquals(s1.launcherText, Some("fo"))
    assertEquals(handled, true)
    assert(effects.toSeq.contains(ShellEffect.UpdateLauncherText("fo")))
  }

  test("backspace on empty string is no-op (stays empty)") {
    val s0 = stateWithOutput.copy(launcherText = Some(""))
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Backspace))
    assertEquals(s1.launcherText, Some(""))
    assertEquals(handled, true)
    assert(effects.toSeq.contains(ShellEffect.UpdateLauncherText("")))
  }

  // ── Submit ─────────────────────────────────────────────────────────

  test("submit with text emits SpawnProcess and HideLauncher") {
    val s0 = stateWithOutput.copy(launcherText = Some("htop"))
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Submit))
    assertEquals(s1.launcherText, None)
    assertEquals(handled, true)
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.HideLauncher))
    assert(effectSeq.contains(ShellEffect.SpawnProcess(List("sh", "-c", "htop"))))
  }

  test("submit with empty text just closes, no SpawnProcess") {
    val s0 = stateWithOutput.copy(launcherText = Some(""))
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Submit))
    assertEquals(s1.launcherText, None)
    assertEquals(handled, true)
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.HideLauncher))
    assert(!effectSeq.exists(_.isInstanceOf[ShellEffect.SpawnProcess]))
  }

  // ── Cancel ─────────────────────────────────────────────────────────

  test("cancel closes launcher without spawning") {
    val s0 = stateWithOutput.copy(launcherText = Some("firefox"))
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Cancel))
    assertEquals(s1.launcherText, None)
    assertEquals(handled, true)
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.HideLauncher))
    assert(!effectSeq.exists(_.isInstanceOf[ShellEffect.SpawnProcess]))
  }

  // ── Input when launcher is closed ──────────────────────────────────

  test("handleInput returns false when launcher is closed") {
    val s0 = stateWithOutput // launcherText = None
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Character('x')))
    assertEquals(handled, false)
    assertEquals(s1.launcherText, None)
    assert(effects.toSeq.isEmpty)
  }

  // ── Keybinding dispatch ────────────────────────────────────────────

  test("Super+Space dispatches OpenLauncher") {
    val event = KeyEvent(KeySym(0x0020), Modifiers.Super, Pressed) // XKB_Space = 0x0020
    assertEquals(KeyBindingMap.default.dispatch(event), OpenLauncher: Action)
  }

  test("Super+R dispatches OpenLauncher") {
    val event = KeyEvent(KeySym(0x0072), Modifiers.Super, Pressed)
    assertEquals(KeyBindingMap.default.dispatch(event), OpenLauncher: Action)
  }

  test("Super+Ctrl+Space dispatches ToggleFloating") {
    val event = KeyEvent(KeySym(0x0020), Modifiers.Super | Modifiers.Ctrl, Pressed)
    assertEquals(KeyBindingMap.default.dispatch(event), ToggleFloating: Action)
  }

  // ── handleKey integration ──────────────────────────────────────────

  test("handleKey with OpenLauncher opens launcher") {
    val s0 = stateWithOutput
    val event = KeyEvent(KeySym(0x0020), Modifiers.Super, Pressed) // Super+Space
    val (s1, effects, handled) = run(s0)(KeyActionHandler.handleKey(event))
    assertEquals(handled, true)
    assertEquals(s1.launcherText, Some(""))
    assert(effects.toSeq.contains(ShellEffect.ShowLauncher))
  }

  // ── PATH candidates ────────────────────────────────────────────────

  test("setCandidates stores the list and ranks against the current text") {
    val s0 = stateWithOutput.copy(launcherText = Some("fir"))
    val (s1, _, _) = run(s0)(LauncherHandler.setCandidates(Vector("firefox", "find", "htop"), complete = false))
    assertEquals(s1.launcherCandidates, Vector("firefox", "find", "htop"))
    assertEquals(s1.launcherMatch, Some("firefox"))
  }

  test("setCandidates with empty text leaves launcherMatch empty") {
    val s0 = stateWithOutput.copy(launcherText = Some(""))
    val (s1, _, _) = run(s0)(LauncherHandler.setCandidates(Vector("firefox", "htop"), complete = false))
    assertEquals(s1.launcherMatch, None)
  }

  test("typing re-ranks against the stored candidates") {
    val s0 = stateWithOutput.copy(launcherText = Some(""), launcherCandidates = Vector("firefox", "htop"))
    val (s1, effects, _) = run(s0)(LauncherHandler.handleInput(LauncherInput.Character('h')))
    assertEquals(s1.launcherText, Some("h"))
    assertEquals(s1.launcherMatch, Some("htop"))
    assert(effects.toSeq.contains(ShellEffect.UpdateLauncherText("h")))
  }

  test("backspace re-ranks and can clear the match") {
    val s0 = stateWithOutput.copy(
      launcherText = Some("htop"),
      launcherCandidates = Vector("firefox", "htop"),
      launcherMatch = Some("htop")
    )
    val (s1, _, _) = run(s0)(LauncherHandler.handleInput(LauncherInput.Backspace))
    assertEquals(s1.launcherText, Some("hto"))
    assertEquals(s1.launcherMatch, Some("htop"))
  }

  test("submit with a best match spawns the match directly, no sh -c") {
    val s0 = stateWithOutput.copy(
      launcherText = Some("fire"),
      launcherCandidates = Vector("firefox"),
      launcherMatch = Some("firefox")
    )
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Submit))
    assertEquals(handled, true)
    assertEquals(s1.launcherText, None)
    assertEquals(s1.launcherCandidates, Vector.empty)
    assertEquals(s1.launcherMatch, None)
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.SpawnProcess(List("firefox"))))
    assert(!effectSeq.exists {
      case ShellEffect.SpawnProcess(List("sh", "-c", _)) => true
      case _                                             => false
    })
  }

  test("submit with no match falls back to sh -c with the typed text") {
    val s0 = stateWithOutput.copy(
      launcherText = Some("echo hi"),
      launcherCandidates = Vector("firefox"),
      launcherMatch = None
    )
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Submit))
    assertEquals(handled, true)
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.SpawnProcess(List("sh", "-c", "echo hi"))))
  }

  test("cancel clears candidates and match along with text") {
    val s0 = stateWithOutput.copy(
      launcherText = Some("fire"),
      launcherCandidates = Vector("firefox"),
      launcherMatch = Some("firefox")
    )
    val (s1, _, _) = run(s0)(LauncherHandler.handleInput(LauncherInput.Cancel))
    assertEquals(s1.launcherText, None)
    assertEquals(s1.launcherCandidates, Vector.empty)
    assertEquals(s1.launcherMatch, None)
  }

  // ── A submit while the scan is still running waits for it ──

  test("open sets launcherScanning and a complete delivery clears it") {
    val s0 = stateWithOutput
    val (s1, _, _) = run(s0)(LauncherHandler.openLauncher)
    assertEquals(s1.launcherScanning, true)
    val (s2, _, _) = run(s1)(LauncherHandler.setCandidates(Vector("htop"), complete = true))
    assertEquals(s2.launcherScanning, false)
  }

  test("submit mid-scan emits no SpawnProcess and keeps the launcher open") {
    val s0 = stateWithOutput.copy(
      launcherText = Some("qz"),
      launcherCandidates = Vector("xqzx"),
      launcherMatch = Some("xqzx"),
      launcherScanning = true
    )
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Submit))
    assertEquals(handled, true)
    assertEquals(s1.launcherText, Some("qz"))
    assertEquals(s1.launcherSubmitPending, true)
    assert(effects.toSeq.isEmpty)
  }

  test(
    "a partial LauncherCandidates during a pending submit runs the best match SO FAR on the " +
      "unfixed logic (regression guard); the complete delivery runs the true best match"
  ) {
    // Unfixed-logic snapshot: acting on `launcherMatch` as it is at Submit
    // time, before the scan ends, spawns "xqzx" — a different program from
    // the one named ("qz" is a substring of "xqzx", tier 2).
    val unfixed = stateWithOutput.copy(
      launcherText = Some("qz"),
      launcherCandidates = Vector("xqzx"),
      launcherMatch = Some("xqzx")
    )
    val (_, unfixedEffects, _) = run(unfixed)(LauncherHandler.handleInput(LauncherInput.Submit))
    assert(unfixedEffects.toSeq.contains(ShellEffect.SpawnProcess(List("xqzx"))))

    // Fixed logic: the same Submit, but with launcherScanning = true, defers.
    val s0 = stateWithOutput.copy(
      launcherText = Some("qz"),
      launcherCandidates = Vector("xqzx"),
      launcherMatch = Some("xqzx"),
      launcherScanning = true
    )
    val (s1, effects1, _) = run(s0)(LauncherHandler.handleInput(LauncherInput.Submit))
    assert(effects1.toSeq.isEmpty)

    // The complete delivery re-ranks against "qz" itself (tier 0, exact) and
    // runs the submit once, with the true best match.
    val (s2, effects2, _) = run(s1)(LauncherHandler.setCandidates(Vector("xqzx", "qz"), complete = true))
    val effectSeq2 = effects2.toSeq
    assertEquals(effectSeq2.count(_.isInstanceOf[ShellEffect.SpawnProcess]), 1)
    assert(effectSeq2.contains(ShellEffect.SpawnProcess(List("qz"))))
    assert(effectSeq2.contains(ShellEffect.HideLauncher))
    assertEquals(s2.launcherText, None)
    assertEquals(s2.launcherSubmitPending, false)
    assertEquals(s2.launcherScanning, false)
  }

  test("Cancel while a submit is pending closes the launcher and spawns nothing") {
    val s0 = stateWithOutput.copy(
      launcherText = Some("qz"),
      launcherCandidates = Vector("xqzx"),
      launcherMatch = Some("xqzx"),
      launcherScanning = true,
      launcherSubmitPending = true
    )
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Cancel))
    assertEquals(handled, true)
    assertEquals(s1.launcherText, None)
    assertEquals(s1.launcherSubmitPending, false)
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.HideLauncher))
    assert(!effectSeq.exists(_.isInstanceOf[ShellEffect.SpawnProcess]))
  }

  test("a character while a submit is pending changes no text") {
    val s0 = stateWithOutput.copy(
      launcherText = Some("qz"),
      launcherScanning = true,
      launcherSubmitPending = true
    )
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Character('x')))
    assertEquals(handled, true)
    assertEquals(s1.launcherText, Some("qz"))
    assert(effects.toSeq.isEmpty)
  }

  test("empty text pending a submit spawns nothing at the complete delivery") {
    val s0 = stateWithOutput.copy(
      launcherText = Some(""),
      launcherScanning = true,
      launcherSubmitPending = true
    )
    val (s1, effects1, _) = run(s0)(LauncherHandler.setCandidates(Vector("htop"), complete = true))
    val effectSeq = effects1.toSeq
    assert(effectSeq.contains(ShellEffect.HideLauncher))
    assert(!effectSeq.exists(_.isInstanceOf[ShellEffect.SpawnProcess]))
    assertEquals(s1.launcherText, None)
  }

  test("submit after the scan's end runs at once") {
    val s0 = stateWithOutput.copy(
      launcherText = Some("htop"),
      launcherCandidates = Vector("htop"),
      launcherMatch = Some("htop"),
      launcherScanning = false
    )
    val (s1, effects, handled) = run(s0)(LauncherHandler.handleInput(LauncherInput.Submit))
    assertEquals(handled, true)
    assertEquals(s1.launcherText, None)
    assertEquals(s1.launcherSubmitPending, false)
    val effectSeq = effects.toSeq
    assert(effectSeq.contains(ShellEffect.SpawnProcess(List("htop"))))
    assert(effectSeq.contains(ShellEffect.HideLauncher))
  }

  test("an empty $PATH still gets one complete delivery") {
    val s0 = stateWithOutput.copy(launcherText = Some(""), launcherScanning = true)
    val (s1, _, _) = run(s0)(LauncherHandler.setCandidates(Vector.empty, complete = true))
    assertEquals(s1.launcherCandidates, Vector.empty)
    assertEquals(s1.launcherScanning, false)
  }
