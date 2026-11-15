package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.ipc.IpcDispatch
import swc.ipc.{IpcCodec, Ok, ReloadConfigCmd}

/**
 * `Super+Ctrl+R` (awesome `awesome.restart`) and IPC
 * `reload-config` ask the shell to re-read the desktop config. The chord goes
 * through `KeyboardHandler.keyPress` on the translated keysym and on the
 * `rawKeysym` fallback; focus stays where it was.
 */
class ReloadConfigChordSpec extends FunSuite with StateHarness:

  private val kid      = KeyboardId("kbd-1")
  private val XKB_r    = 0x0072
  private val NoSymbol = 0x0000
  private val superCtrl = Modifiers.Super | Modifiers.Ctrl

  private def press(sym: Int, raw: Int, mods: Modifiers = superCtrl): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 27, 7L)

  private def drive(s: CompositorState, e: InputEvent) =
    val (s1, effects, _) = run(s)(InputHandler.handle(e))
    (s1, effects.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]))

  private def withWindow: CompositorState =
    val (s1, _, id) = run(stateWithOutput)(WindowHandler.createWindow(Some("a"), None))
    run(s1)(WindowHandler.mapWindow(id, out1, Some("a"), None))._1

  test("dispatch: Super+Ctrl+R => ReloadConfig") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_r), superCtrl, Pressed)), ReloadConfig: Action)
  }

  for (name, e) <- List(
      "translated"         -> press(XKB_r, XKB_r),
      "rawKeysym fallback" -> press(NoSymbol, XKB_r))
  do
    test(s"Super+Ctrl+R ($name): ReloadConfig only, key consumed, focus kept") {
      val s0 = withWindow
      val (s1, effects) = drive(s0, e)
      assertEquals(effects, Seq(ShellEffect.ReloadConfig))
      assertEquals(s1.activeFocusModel.focused, s0.activeFocusModel.focused)
      assert(s1.activeFocusModel.focused.isDefined)
    }

  test("Super+Ctrl+R with no output: still a reload (the file is global)") {
    val (_, effects, handled) =
      run(CompositorState.empty)(KeyActionHandler.handleKey(KeyEvent(KeySym(XKB_r), superCtrl, Pressed)))
    assert(handled)
    assertEquals(effects.toSeq, Seq(ShellEffect.ReloadConfig))
  }

  test("Super+R stays the launcher, Super+Shift+R the last workspace") {
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_r), Modifiers.Super, Pressed)), OpenLauncher: Action)
    assertEquals(KeyBindingMap.default.dispatch(KeyEvent(KeySym(XKB_r), Modifiers.Super | Modifiers.Shift, Pressed)),
      PreviousWorkspace: Action)
  }

  test("while locked, Super+Ctrl+R reaches the lock surface") {
    assertEquals(SessionLockHandler.keyAction(ReloadConfig), Passthrough: Action)
  }

  test("default map: help entry for Super+Ctrl+R") {
    val help = KeyBindingMap.default.help
    assert(help.exists(e => e.group == "GENERAL" && e.chord == "Super+Ctrl+R" && e.text == "Reload config"), help)
  }

  // ── IPC ──────────────────────────────────────────────────────────────

  test("""IPC: {"cmd":"reload-config"} parses and round-trips""") {
    assertEquals(IpcCodec.parse("""{"cmd":"reload-config"}"""), Right(ReloadConfigCmd))
    assertEquals(IpcCodec.encodeCommand(ReloadConfigCmd), """{"cmd":"reload-config"}""")
  }

  test("IPC: reload-config returns Ok and emits ReloadConfig, state unchanged") {
    val s0 = withWindow
    val (s1, effects, resp) = run(s0)(IpcDispatch.dispatch(ReloadConfigCmd))
    assertEquals(resp, Ok)
    assertEquals(effects.toSeq, Seq(ShellEffect.ReloadConfig))
    assertEquals(s1, s0)
  }
