package core.state

import core.windows.WindowId
import core.output.OutputId
import core.input.KeyboardId

/**
 * Side effects that pure event handling produces as values.
 *
 * The compositor shell interprets these by calling into wlroots / POSIX.
 * Keeping them as an ADT means the pure pipeline is testable on the JVM
 * without any C dependencies.
 */
enum ShellEffect:
  /** Recompute tile geometry for a specific output and apply to windows. */
  case RetileOutput(id: OutputId)
  /** Recompute tile geometry for all outputs. */
  case Retile
  /** Notify the seat that `id` has keyboard focus; activate the toplevel. */
  case SetKeyboardFocus(id: WindowId)
  /** Clear keyboard focus from the seat. */
  case ClearKeyboardFocus
  /** Fork+exec a process with the given argv. */
  case SpawnProcess(args: List[String])
  /**
   * fork+exec a session-end process (`agent.wipeCommand`) the
   * shell waits for, bounded, before it exits — a `SpawnProcess` child can
   * die with the compositor's cgroup before it has done its work.
   */
  case SpawnSessionEnd(args: List[String])
  /** Send a close request to the toplevel for `id`. */
  case CloseWindow(id: WindowId)
  /** Terminate the Wayland display event loop (orderly shutdown). */
  case TerminateDisplay
  /** Show a window's scene node (make visible). */
  case ShowWindow(id: WindowId)
  /** Hide a window's scene node (make invisible). */
  case HideWindow(id: WindowId)
  /** Warp the cursor to a position (used when focusing an output). */
  case WarpCursor(x: Int, y: Int)
  /** Raise a window's scene node to the top of the z-order. */
  case RaiseWindow(id: WindowId)
  /** Configure a toplevel for fullscreen (size to full output area). */
  case SetFullscreen(id: WindowId, x: Int, y: Int, w: Int, h: Int)
  /** Restore a toplevel from fullscreen (retile will set the correct size). */
  case UnsetFullscreen(id: WindowId)
  /**
   * Tell the toplevel it is (un)maximized (configure state). On
   * the way in the shell records the window's geometry (the floating base);
   * on the way out it puts a floating window back there. The retile that
   * follows places it.
   */
  case SetMaximized(id: WindowId, maximized: Boolean)
  /**
   * Move the window's scene node into the scene layer for
   * `layer` (normal / keep-on-top / fullscreen), on top within it.
   */
  case SetStackLayer(id: WindowId, layer: core.windows.StackLayer)
  /** Adjust display backlight by a relative percentage (e.g. +10, -10). */
  case AdjustBrightness(deltaPercent: Int)
  /** Adjust keyboard backlight by a relative step (e.g. +1, -1). */
  case AdjustKbdBrightness(delta: Int)
  /** Set gamma brightness factor on all outputs (0.1 to 1.0). */
  case SetGamma(factor: Float)
  /** Set the idle auto-lock timeout (milliseconds) and re-arm the idle timer. 0 disables. */
  case SetIdleTimeout(ms: Long)
  /** Power all outputs off (DPMS) when `off` is true, or back on when false. No lock/suspend/exit. */
  case SetScreenOff(off: Boolean)
  /** Set the screen-off (DPMS) idle timeout (milliseconds) and re-arm its timer. 0 disables. */
  case SetScreenOffTimeout(ms: Long)
  /**
   * Commit every output off, then on with its configured mode `ms`
   * later (wl timer). A request while one is pending restarts the timer.
   * Leaves `screenOff` and the idle timers alone.
   */
  case ScreenCycle(ms: Long)
  /**
   * Re-read the desktop config and re-apply it to the connected
   * outputs (position, transform, mode). A read or parse error keeps the
   * running configuration and is logged.
   */
  case ReloadConfig
  /**
   * Switch to virtual terminal `vt` (`wlr_session_change_vt`).
   * No session (headless / nested) = no-op, logged.
   */
  case ChangeVt(vt: Int)
  /**
   * The session is locked. The shell covers every output with the
   * solid lock colour above all other scene nodes and drops window focus.
   */
  case SessionLocked
  /** The lock client unlocked; the shell removes the cover. */
  case SessionUnlocked
  /**
   * Pointer motion while locked. The shell delivers it to the lock
   * surface under the cursor, or clears pointer focus.
   */
  case LockPointerMotion(time: Long)
  /** Show the launcher popup widget. */
  case ShowLauncher
  /** Hide the launcher popup widget. */
  case HideLauncher
  /** Update the launcher text display. */
  case UpdateLauncherText(text: String)
  /** Show the agent chat overlay on the focused output. */
  case ShowChat
  /** Hide the agent chat overlay. */
  case HideChat
  /** Re-raster the chat overlay from `CompositorState.chat`. */
  case UpdateChat
  /**
   * Answer query `id`. The shell feeds the answer back as
   * `InputEvent.Chat` events (with no agent configured: an echo, next loop
   * iteration).
   */
  case AgentQuery(id: Long, text: String)
  /**
   * The overlay closed while query `id` was in flight; the shell
   * writes a `cancel` line to the agent (nothing with the echo backend).
   */
  case AgentCancel(id: Long)
  /** Put the scratch window `id` over `output`'s usable area. */
  case ShowScratch(id: WindowId, output: OutputId)
  /** Park the scratch window `id` out of sight (also after a claim). */
  case HideScratch(id: WindowId)
  /**
   * The session locked while the scratch slot holds the agent view;
   * the shell sends `SIGHUP` to its client pid, the window's lock cue
   * (`agentui.wipeOnLock`). Shown or hidden alike, never on a toggle.
   */
  case LockCue(pid: Int)
  /** A line for the compositor's log. */
  case Warning(message: String)

  // Keyboard device management
  /** Make `id` the active keyboard for the seat. */
  case SetActiveKeyboard(id: KeyboardId)
  /** Forward a key event to the currently focused client. */
  case ForwardKeyToClient(keyboardId: KeyboardId, time: Long, keycode: Int, pressed: Boolean)

  // Pointer focus management
  /** Notify the seat that the pointer entered `windowId` at surface coords. */
  case PointerEnter(windowId: WindowId, sx: Double, sy: Double)
  /**
   * The pointer entered a layer-shell surface (no `WindowId`).
   * The shell resolves the exact `wlr_surface` under the cursor itself, the
   * same as `PointerEnter`.
   */
  case SurfaceEnter(sx: Double, sy: Double)
  /** Deliver a pointer motion event in surface-local coordinates. */
  case PointerMotion(time: Long, sx: Double, sy: Double)
  /** Clear the seat's pointer focus. */
  case ClearPointerFocus
  /** Restore the default cursor image. */
  case SetDefaultCursor
  /** Send a button event to the pointer-focused client (not for a `Super`-drag). */
  case ForwardPointerButton(time: Long, button: Int, pressed: Boolean)

  // Window geometry (from grab computation)
  /** Move a toplevel's scene node to `(x, y)`. */
  case MoveWindow(id: WindowId, x: Int, y: Int)
  /** Resize and reposition a toplevel to the given rect. */
  case ResizeWindow(id: WindowId, x: Int, y: Int, w: Int, h: Int)
