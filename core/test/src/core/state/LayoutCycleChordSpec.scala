package core.state

import munit.FunSuite
import kyo.*
import core.input.*
import core.ipc.IpcDispatch
import swc.ipc.{ListOutputs, OutputsListed, GetStatus, StatusResponse}
import core.layout.{LayoutKind, MasterStackConfig}
import core.output.OutputId

/**
 * `Super+Shift+Space` / `Super+Ctrl+Shift+Space` step the active
 * workspace's layout tile -> max -> floating (awesome `awful.layout.inc(±1)`),
 * wrapping; tileleft, tilebottom, tiletop come after tile,
 * fairv, fairh after tiletop; `Super+Space` stays the launcher. Master width/count chords act
 * only in the tile layouts; elsewhere they are consumed, change nothing and
 * keep focus. IPC reports each output's active-workspace layout. Every chord
 * goes through `KeyboardHandler.keyPress` on the translated keysym and on the
 * `rawKeysym` fallback.
 */
class LayoutCycleChordSpec extends FunSuite with StateHarness:

  private val kid       = KeyboardId("kbd-1")
  private val XKB_space = 0x0020
  private val XKB_h     = 0x0068
  private val XKB_l     = 0x006c
  private val NoSymbol  = 0x0000
  private val SuperShift     = Modifiers.Super | Modifiers.Shift
  private val SuperCtrl      = Modifiers.Super | Modifiers.Ctrl
  private val SuperCtrlShift = Modifiers.Super | Modifiers.Ctrl | Modifiers.Shift

  private def press(sym: Int, raw: Int, mods: Modifiers): InputEvent =
    InputEvent.KeyPress(kid, KeySym(sym), KeySym(raw), mods, 65, 7L)

  /** The chord as XKB translates it, and with only the raw keysym to match. */
  private def both(sym: Int, mods: Modifiers) = List(
    "translated"         -> press(sym, sym, mods),
    "rawKeysym fallback" -> press(NoSymbol, sym, mods),
  )

  private def drive(s: CompositorState, e: InputEvent) =
    val (s1, effects, _) = run(s)(InputHandler.handle(e))
    (s1, effects.toSeq.filterNot(_.isInstanceOf[ShellEffect.SetActiveKeyboard]))

  private def layout(s: CompositorState): LayoutKind = s.activeWorkspace.get.layout

  private def withWindow: CompositorState =
    val (s1, _, id) = run(stateWithOutput)(WindowHandler.createWindow(Some("a"), None))
    run(s1)(WindowHandler.mapWindow(id, out1, Some("a"), None))._1

  private def inLayout(k: LayoutKind): CompositorState =
    withWindow.updateFocusedWorkspace(_.copy(layout = k))

  test("dispatch: Super+Shift+Space => NextLayout, Super+Ctrl+Shift+Space => PrevLayout, Super+Space => OpenLauncher") {
    val m = KeyBindingMap.default
    assertEquals(m.dispatch(KeyEvent(KeySym(XKB_space), SuperShift, Pressed)), NextLayout: Action)
    assertEquals(m.dispatch(KeyEvent(KeySym(XKB_space), SuperCtrlShift, Pressed)), PrevLayout: Action)
    assertEquals(m.dispatch(KeyEvent(KeySym(XKB_space), Modifiers.Super, Pressed)), OpenLauncher: Action)
  }

  test("a new workspace is in the tile layout") {
    assertEquals(layout(stateWithOutput), LayoutKind.Tile)
  }

  /** awesome's default order, tile variants after tile, fair after them. */
  private val cycleOrder = List(
    LayoutKind.Tile, LayoutKind.TileLeft, LayoutKind.TileBottom, LayoutKind.TileTop,
    LayoutKind.Fair, LayoutKind.FairHorizontal, LayoutKind.Max, LayoutKind.Floating)

  private def walk(e: InputEvent): List[LayoutKind] =
    cycleOrder.indices.scanLeft(withWindow)((s, _) => drive(s, e)._1).map(layout).toList

  for (how, e) <- both(XKB_space, SuperShift) do
    test(s"Super+Shift+Space ($how): tile -> tileleft -> tilebottom -> tiletop -> fairv -> fairh -> max -> floating -> tile, retiling the output") {
      val (s1, e1) = drive(withWindow, e)
      assertEquals(layout(s1), LayoutKind.TileLeft)
      assertEquals(e1, Seq(ShellEffect.RetileOutput(out1)))
      assertEquals(walk(e), cycleOrder :+ LayoutKind.Tile)
      val sEnd = cycleOrder.indices.foldLeft(withWindow)((s, _) => drive(s, e)._1)
      assertEquals(sEnd.activeFocusModel.focused, withWindow.activeFocusModel.focused)
    }

  for (how, e) <- both(XKB_space, SuperCtrlShift) do
    test(s"Super+Ctrl+Shift+Space ($how): tile -> floating -> max -> fairh -> fairv -> tiletop -> tilebottom -> tileleft -> tile") {
      val (s1, e1) = drive(withWindow, e)
      assertEquals(layout(s1), LayoutKind.Floating)
      assertEquals(e1, Seq(ShellEffect.RetileOutput(out1)))
      assertEquals(walk(e), LayoutKind.Tile :: cycleOrder.reverse)
    }

  for (how, e) <- both(XKB_space, Modifiers.Super) do
    test(s"Super+Space ($how) still opens the launcher, layout unchanged") {
      val (s1, e1) = drive(withWindow, e)
      assertEquals(layout(s1), LayoutKind.Tile)
      val (sl, el, _) = run(withWindow)(LauncherHandler.openLauncher)
      assertEquals(s1.outputs, sl.outputs)
      assertEquals(e1, el.toSeq)
    }

  test("the layout is per workspace") {
    val (s1, _) = drive(withWindow, press(XKB_space, XKB_space, SuperShift))
    val (s2, _, _) = run(s1)(core.state.WorkspaceHandler.switchWorkspace(core.output.WorkspaceId(2)))
    assertEquals(layout(s2), LayoutKind.Tile)
    val (s3, _, _) = run(s2)(core.state.WorkspaceHandler.switchWorkspace(core.output.WorkspaceId(1)))
    assertEquals(layout(s3), LayoutKind.TileLeft)
  }

  test("no focused output: layout chord is consumed, nothing changes") {
    val s0 = CompositorState.empty
    val (s1, e1) = drive(s0, press(XKB_space, XKB_space, SuperShift))
    assertEquals(s1.outputs, s0.outputs)
    assertEquals(e1, Seq.empty)
  }

  // ── Master width/count only in tile ─────────────────────────────────

  private val masterChords = List(
    "Super+H"       -> (XKB_h, Modifiers.Super),
    "Super+Ctrl+H"  -> (XKB_h, SuperCtrl),
    "Super+Ctrl+L"  -> (XKB_l, SuperCtrl),
    "Super+Shift+H" -> (XKB_h, SuperShift),
    "Super+Shift+L" -> (XKB_l, SuperShift),
  )

  for
    k <- List(LayoutKind.Fair, LayoutKind.FairHorizontal, LayoutKind.Max, LayoutKind.Floating)
    (name, (sym, mods)) <- masterChords
    (how, e) <- both(sym, mods)
  do
    test(s"$name ($how) in $k: consumed, config unchanged, focus kept") {
      val s0 = inLayout(k)
      val (s1, e1) = drive(s0, e)
      assertEquals(s1.activeTilingConfig, s0.activeTilingConfig)
      assertEquals(s1.activeFocusModel.focused, s0.activeFocusModel.focused)
      assertEquals(e1, Seq.empty)
    }

  for
    k <- List(LayoutKind.Tile, LayoutKind.TileLeft, LayoutKind.TileBottom, LayoutKind.TileTop)
    (name, (sym, mods)) <- masterChords
    (how, e) <- both(sym, mods)
  do
    test(s"$name ($how) in $k: changes the config") {
      val s0 = inLayout(k).updateFocusedWorkspace(_.copy(tilingConfig = MasterStackConfig(0.5, 2)))
      val (s1, e1) = drive(s0, e)
      assertNotEquals(s1.activeTilingConfig, s0.activeTilingConfig)
      assertEquals(e1, Seq(ShellEffect.RetileOutput(out1)))
    }

  // ── IPC ─────────────────────────────────────────────────────────────

  test("IPC list-outputs and status carry the active workspace's layout") {
    val s0 = inLayout(LayoutKind.Max)
    val (_, _, listed) = run(s0)(IpcDispatch.dispatch(ListOutputs))
    assertEquals(listed.asInstanceOf[OutputsListed].outputs.map(_.layout), List("max"))
    val (_, _, status) = run(s0)(IpcDispatch.dispatch(GetStatus))
    assertEquals(status.asInstanceOf[StatusResponse].outputs.map(_.layout), List("max"))
    val (_, _, tiled) = run(withWindow)(IpcDispatch.dispatch(ListOutputs))
    assertEquals(tiled.asInstanceOf[OutputsListed].outputs.map(_.layout), List("tile"))
    val (_, _, top) = run(inLayout(LayoutKind.TileTop))(IpcDispatch.dispatch(ListOutputs))
    assertEquals(top.asInstanceOf[OutputsListed].outputs.map(_.layout), List("tiletop"))
    val (_, _, fair) = run(inLayout(LayoutKind.FairHorizontal))(IpcDispatch.dispatch(ListOutputs))
    assertEquals(fair.asInstanceOf[OutputsListed].outputs.map(_.layout), List("fairh"))
  }
