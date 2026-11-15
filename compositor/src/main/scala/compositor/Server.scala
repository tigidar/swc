package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.*
import compositor.ffi.Wlroots.*
import compositor.ffi.Helpers.*

import core.windows.{WindowId, StackLayer}
import core.state.{CompositorConfig, CompositorState}
import core.output.{OutputConfig, OutputId}
import swc.ipc.{Capability, Sockets}

/** Per-output FFI state: output pointer and commit bookkeeping. */
private[compositor] class OutputCtx(
  val output: Ptr[WlrOutput],
  val id: OutputId,
  var frameCommitFailures: Int = 0,
  var listeners: List[Ptr[Byte]] = Nil
)

/** Signal/listener helper: allocate a listener, register it, store context. */
object Listeners:
  import scala.collection.mutable
  private val contexts = mutable.HashMap.empty[Ptr[Byte], AnyRef]

  def listen(signal: Ptr[Byte], callback: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit], ctx: AnyRef = null): Ptr[Byte] =
    val listener = helper_create_listener(callback)
    if ctx != null then contexts(listener) = ctx
    helper_signal_add(signal, listener)
    listener

  def getContext[A <: AnyRef](listener: Ptr[Byte]): A =
    contexts(listener).asInstanceOf[A]

  def remove(listener: Ptr[Byte]): Unit =
    contexts.remove(listener)
    helper_destroy_listener(listener)

/** Compositor state — single-threaded event loop. */
object Server:
  // FFI handles (set once at init)
  var display: Ptr[WlDisplay] = null
  var backend: Ptr[WlrBackend] = null
  // The libseat session owning the VT. Null under the headless backend.
  // Destroying it on exit is what releases VT control back to logind.
  var session: Ptr[WlrSession] = null
  var renderer: Ptr[WlrRenderer] = null
  var allocator: Ptr[WlrAllocator] = null
  var scene: Ptr[WlrScene] = null
  var outputLayout: Ptr[WlrOutputLayout] = null
  var sceneOutputLayout: Ptr[WlrSceneOutputLayout] = null
  var seat: Ptr[WlrSeat] = null
  var cursor: Ptr[WlrCursor] = null
  var xcursorMgr: Ptr[WlrXcursorManager] = null
  // A client's `wl_pointer.set_cursor` image is shown (not swc's
  // `default`); a cursor reload leaves it alone.
  var clientCursor: Boolean = false
  var bgRect: Ptr[Byte] = null // background scene rect

  // Read-only config (set once at startup, injected via Env)
  var config: CompositorConfig = CompositorConfig.default

  // Per-connector entries of /etc/swc/config.json, read at
  // start-up and again on reload-config.
  var outputConfigs: Map[String, OutputConfig] = Map.empty

  // Names of outputs placed as a mirror of another connector (an
  // auto layout entry positioned at the source's layout position via
  // `wlr_scene_output_set_position`, never an `InputEvent.OutputAdded` — the
  // core never sees them, so they get no workspaces of their own).
  var mirrors: Set[String] = Set.empty

  // The `ipcSockets` key of /etc/swc/config.json, read at
  // start-up (ConfigFile.readConfig) and compared, never applied, on
  // reload-config — IpcServer.init already ran by the time a reload fires.
  var ipcGrants: List[(String, Capability)] = Sockets.defaults

  // The on outputs a `SetGamma` effect could not apply
  // (LUT size 0). Effects.executeEffect sets it; ConfigFile.reloadConfig and
  // IpcServer.runLine (`gamma-set`/`gamma-reset`) each read and clear it
  // right after running the effect, for their own IPC reply. reloadConfig
  // also resets it before running the reload's effects, so a `gamma-set`/
  // `gamma-reset` that ran outside a reload leaves nothing stale behind.
  var gammaNotApplied: List[String] = Nil

  // Pure compositor state (managed by EventHandler)
  var wm: CompositorState = CompositorState.empty

  /** Commit new state from an `EventHandler.run`/`runAbort` result and let
    * IPC subscribers know if the status bar actually changed. The
    * one path every wm-committing callback funnels through — direct field
    * tweaks that never show up in `StatusResponse` (e.g. `lastActivityMs`)
    * skip it on purpose. */
  private[compositor] def commitState(ns: CompositorState): Unit =
    wm = ns
    IpcServer.statusChanged(wm)

  // FFI bridge maps
  var ptrMap: Map[WindowId, Ptr[WlrXdgToplevel]] = Map.empty
  var sceneTreeMap: Map[WindowId, Ptr[WlrSceneTree]] = Map.empty
  var outputPtrMap: Map[OutputId, Ptr[WlrOutput]] = Map.empty

  // Input devices (keyboard pointer + its listener pointers)
  var keyboards: List[(Ptr[WlrKeyboard], List[Ptr[Byte]])] = Nil

  // libinput pointer devices (device + its destroy listener),
  // tracked so `reload-config` can re-apply `config.pointer` to each one.
  var pointers: List[(Ptr[WlrInputDevice], Ptr[Byte])] = Nil

  // Layer shell
  var layerShell: Ptr[WlrLayerShellV1] = null
  var layerTrees: Array[Ptr[WlrSceneTree]] = new Array(4)
  var appTree: Ptr[WlrSceneTree] = null
  /** Children of appTree, bottom to top, one per [[StackLayer]]. */
  var stackTrees: Map[StackLayer, Ptr[WlrSceneTree]] = Map.empty

  // Per-output FFI tracking (damage, output ptr)
  var outputCtxs: List[OutputCtx] = Nil

  // FFI focus tracking
  var lastActivatedId: Option[WindowId] = None

  // Pointer constraints
  var pointerConstraints: Ptr[WlrPointerConstraintsV1] = null
  var activeConstraint: Ptr[WlrPointerConstraintV1] = null

  // Relative pointer
  var relativePointerMgr: Ptr[WlrRelativePointerManagerV1] = null

  // Pointer gestures
  var pointerGestures: Ptr[WlrPointerGesturesV1] = null

  // virtual-keyboard/virtual-pointer managers, created only under
  // SWC_VIRTUAL_INPUT=1 (headless tests) — any client could inject input.
  var virtualInput: Boolean = false
  var virtualKeyboardMgr: Ptr[WlrVirtualKeyboardManagerV1] = null
  var virtualPointerMgr: Ptr[WlrVirtualPointerManagerV1] = null

  // xdg-activation-v1: activation requests mark windows urgent
  var xdgActivation: Ptr[WlrXdgActivationV1] = null

  // Global listeners (cleaned up on shutdown)
  var globalListeners: List[Ptr[Byte]] = Nil

  // Idle auto-lock timer (self-rearming; fires when no input for idleTimeoutMs)
  var idleTimer: Ptr[WlEventSource] = null

  // Screen-off (DPMS) timer (self-rearming; fires when no input for
  // screenOffTimeoutMs → powers outputs off without locking/suspending/exiting)
  var dpmsTimer: Ptr[WlEventSource] = null

  // The pending "on" half of a screen cycle (one-shot, created on
  // first use; a new cycle re-arms it)
  var screenCycleTimer: Ptr[WlEventSource] = null

  // The agent view's window. Shown: in scratchTree (above TOP, below
  // the launcher, OVERLAY and LOCK). Parked: in the disabled scratchHiddenTree.
  var scratchTree: Ptr[WlrSceneTree] = null
  var scratchHiddenTree: Ptr[WlrSceneTree] = null

  // Launcher widget
  var launcherTree: Ptr[WlrSceneTree] = null
  var launcherSceneBuf: Ptr[WlrSceneBuffer] = null
  var launcherBuf: Ptr[WlrBuffer] = null

  // Agent chat overlay (same layer as the launcher)
  var chatTree: Ptr[WlrSceneTree] = null
  var chatSceneBuf: Ptr[WlrSceneBuffer] = null
  var chatBuf: Ptr[WlrBuffer] = null
