package core.input

import core.geometry.Rect
import core.output.OutputId
import core.windows.WindowId

/**
 * Algebra of input events produced by the compositor shell and consumed by
 * the pure `InputHandler` pipeline. Each variant carries the primitive data
 * that the shell has extracted from wlroots, so the pure model can decide
 * what `ShellEffect`s to emit and how to update `CompositorState` without
 * any C or FFI access.
 */
sealed trait InputEvent

object InputEvent:

  // Output lifecycle

  case class OutputAdded(
    id:      OutputId,
    width:   Int,
    height:  Int,
    layoutX: Int,
    layoutY: Int
  ) extends InputEvent

  case class OutputRemoved(id: OutputId) extends InputEvent

  case class UsableAreaChanged(id: OutputId, area: Rect) extends InputEvent

  /** the shell placed the window (scene-node position and configured size); recorded, not re-applied. */
  case class WindowGeometryChanged(id: WindowId, geometry: Rect) extends InputEvent

  /** wlroots moved or resized an output already in the layout. */
  case class OutputGeometryChanged(
    id:      OutputId,
    width:   Int,
    height:  Int,
    layoutX: Int,
    layoutY: Int
  ) extends InputEvent

  // Keyboard device lifecycle

  case class KeyboardAdded(id: KeyboardId)   extends InputEvent
  case class KeyboardRemoved(id: KeyboardId) extends InputEvent

  // Key events — compositor has already resolved keysyms and modifiers.

  case class KeyPress(
    keyboardId: KeyboardId,
    keysym:     KeySym,
    rawKeysym:  KeySym,
    modifiers:  Modifiers,
    keycode:    Int,
    time:       Long
  ) extends InputEvent

  case class KeyRelease(
    keyboardId: KeyboardId,
    keycode:    Int,
    time:       Long
  ) extends InputEvent

  // Window lifecycle

  case class WindowCreated(
    id:    WindowId,
    title: Option[String],
    appId: Option[String]
  ) extends InputEvent

  case class WindowMapped(
    id:       WindowId,
    outputId: OutputId,
    title:    Option[String],
    appId:    Option[String],
    /** The client's pid, for the scratch slot's claim rule (the shell fills it in). */
    clientPid: Option[Int] = None
  ) extends InputEvent

  /** The sidecar's pid, known to the shell: it spawned it, or read `ui.pid`. */
  case class ScratchClaimant(pid: Int) extends InputEvent

  /** The client set its title or app id (`xdg_toplevel.set_title` / `set_app_id`); both carry the current values. */
  case class WindowPropsChanged(
    id:    WindowId,
    title: Option[String],
    appId: Option[String]
  ) extends InputEvent

  case class WindowUnmapped(id: WindowId)   extends InputEvent
  case class WindowDestroyed(id: WindowId)  extends InputEvent

  // Client-requested window operations

  case class RequestMove(
    id:      WindowId,
    cursorX: Double,
    cursorY: Double,
    windowX: Int,
    windowY: Int
  ) extends InputEvent

  case class RequestResize(
    id:      WindowId,
    edges:   Int,
    cursorX: Double,
    cursorY: Double,
    windowX: Int,
    windowY: Int,
    windowW: Int,
    windowH: Int
  ) extends InputEvent

  case class RequestFullscreen(id: WindowId) extends InputEvent

  /** xdg_toplevel.set_minimized from the client. */
  case class RequestMinimize(id: WindowId) extends InputEvent

  /** xdg_toplevel.set_maximized / unset_maximized from the client. */
  case class RequestMaximize(id: WindowId, maximized: Boolean) extends InputEvent

  /** xdg_activation_v1.activate naming the window's surface. */
  case class RequestActivate(id: WindowId) extends InputEvent

  // Pointer events — PointerFocus already resolved by the shell via hit-test.

  case class PointerMoved(
    cursorX: Double,
    cursorY: Double,
    time:    Long,
    focus:   PointerFocus
  ) extends InputEvent

  /**
   * `modifiers`: the seat's modifier mask at the press; `window`: layout
   * geometry of the window under the cursor (`focus`), the start of a
   * `Super`-drag.
   */
  case class PointerButton(
    button:    Int,
    pressed:   Boolean,
    time:      Long,
    cursorX:   Double,
    cursorY:   Double,
    focus:     PointerFocus,
    modifiers: Modifiers    = Modifiers.None,
    window:    Option[Rect] = None
  ) extends InputEvent

  /**
   * The shell's `$PATH` scan. The walk runs in timer
   * steps, dispatching this event after each directory, not after the
   * launcher opens. Carries the deduplicated candidate list (names so far) for
   * [[core.state.LauncherHandler]] to rank against the typed text.
   * `complete` marks the delivery that ends the walk — an empty
   * `$PATH` still gets exactly one, with `complete = true`.
   */
  case class LauncherCandidates(names: Vector[String], complete: Boolean) extends InputEvent

  /** An answer to a chat query, from the agent or the shell's echo. */
  case class Chat(event: core.ipc.ChatEvent) extends InputEvent

  /**
   * The agent supervisor's own transcript line (an exit, the
   * restart limit, an undecodable line). `endsQuery` clears the pending id.
   */
  case class AgentNotice(message: String, endsQuery: Boolean) extends InputEvent
