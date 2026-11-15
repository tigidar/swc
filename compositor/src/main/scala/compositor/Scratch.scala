package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{errno, signal as libcSignal, stdlib}
import scala.scalanative.posix.errno.ENOENT
import scala.scalanative.posix.signal.{kill, SIGHUP, SIGPIPE}
import scala.scalanative.posix.sys.stat
import scala.scalanative.posix.sys.statOps.statOps
import scala.scalanative.posix.sys.wait.{waitpid, WNOHANG}
import scala.scalanative.posix.unistd.{execvp, fork, getuid, _exit}
import scala.scalanative.unsigned.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Helpers.*

import core.config.ScratchSidecar
import core.geometry.Rect
import core.input.InputEvent
import core.output.OutputId
import core.state.{EventHandler, InputHandler}
import core.windows.{StackLayer, WindowId}
import kyo.Frame

/**
 * The agent view's scratch slot, shell side (the state machine is
 * `core.state.ScratchHandler`). The window's scene tree goes to `scratchTree`
 * when shown and to the disabled `scratchHiddenTree` when parked; its popups
 * hang off that tree and go with it.
 *
 * The claimant pid: `agentui.command`, a **single** fork, so the pid is the
 * exec'd client's own (a double fork would hide it); else `ui.pid`
 * ([[readPidFile]]). The child is reaped by a 1 Hz poll of that pid while it
 * lives: `SIGCHLD` is unusable (a process-wide disposition, see
 * `Processes.spawnProcess`), and there is no pipe to see an EOF on. Once it is
 * reaped the pid can be reused, so the claimant is dropped.
 */
private[compositor] object Scratch:
  import Server.*
  import Log.logLine
  import Effects.executeEffect

  /** `agentui.command` (`ConfigFile`); read once at start. */
  var command: Option[List[String]] = None

  /** A claimant no client has: `wl_client_get_credentials` pids are positive. */
  private val NoClaimant = 0
  private val ReapPollMs = 1000

  private var child: Int = -1
  private var reapTimer: Ptr[WlEventSource] = null
  private var parked: Set[WindowId] = Set.empty
  private var shownOn: Option[OutputId] = None
  /** The rect last sent: a usable-area pass with no change sends no configure. */
  private var placed: Option[Rect] = None

  // ── The scene ─────────────────────────────────────────────────────────

  /** `ShowScratch`: over `oid`'s usable area; the keyboard follows in `SetKeyboardFocus`. */
  def show(id: WindowId, oid: OutputId): Unit =
    sceneTreeMap.get(id).foreach { st =>
      val node = st.asInstanceOf[Ptr[WlrSceneNode]]
      helper_scene_node_reparent(node, scratchTree)
      helper_scene_node_raise_to_top(node)
      parked = parked - id
      shownOn = Some(oid)
      placed = None
      place(id, oid)
      Pointer.processMotion(0.toUInt)
    }

  /**
   * `HideScratch`, also at a claim and for a window going away. Nothing here
   * sends a focus: the focus effect that follows it does, or the lock.
   */
  def hide(id: WindowId): Unit =
    sceneTreeMap.get(id).foreach { st =>
      helper_scene_node_reparent(st.asInstanceOf[Ptr[WlrSceneNode]], scratchHiddenTree)
      parked = parked + id
      shownOn = None
      placed = None
      if lastActivatedId.contains(id) then
        // A window going away has left the slot: no configure for it.
        if wm.scratch.window.contains(id) then ptrMap.get(id).foreach(helper_xdg_toplevel_set_activated(_, 0))
        lastActivatedId = None
      Pointer.processMotion(0.toUInt)
    }

  /** After a map: parked at an earlier map, but not claimed by this one. It tiles, so it must be seen. */
  def mapped(id: WindowId): Unit =
    if parked(id) && !wm.scratch.window.contains(id) then
      parked = parked - id
      for st <- sceneTreeMap.get(id); parent <- stackTrees.get(StackLayer.Normal) do
        helper_scene_node_reparent(st.asInstanceOf[Ptr[WlrSceneNode]], parent)

  def forget(id: WindowId): Unit =
    parked = parked - id

  /** Each retile: the usable area changed, or the output went, and the shown window follows. */
  def rearrange(): Unit =
    for
      id  <- wm.scratch.window if wm.scratch.shown
      oid <- shownOn.filter(wm.outputs.contains).orElse(wm.focusedOutput)
    do
      shownOn = Some(oid)
      place(id, oid)

  private def place(id: WindowId, oid: OutputId): Unit =
    for out <- wm.outputs.get(oid); toplevel <- ptrMap.get(id); st <- sceneTreeMap.get(id) do
      val rect = Decorations.clientRect(id, out.usableArea)
      if !placed.contains(rect) then
        placed = Some(rect)
        helper_xdg_toplevel_set_size(toplevel, rect.w, rect.h)
        helper_scene_node_set_position(st.asInstanceOf[Ptr[WlrSceneNode]], rect.x, rect.y)

  /**
   * `LockCue`, `SIGHUP` to the agent view's client: its lock cue
   * (`agentui.wipeOnLock`). One log line either way.
   */
  def lockCue(pid: Int): Unit =
    if kill(pid, SIGHUP) == 0 then logLine(s"[compositor] lock: SIGHUP to agent view pid $pid")
    else logLine(s"[compositor] warning: lock: SIGHUP to agent view pid $pid failed (errno ${errno.errno})")

  // ── The claimant ──────────────────────────────────────────────────────

  private def setClaimant(pid: Int): Unit =
    val (ns, effs, _) = EventHandler.run(config, wm)(InputHandler.handle(InputEvent.ScratchClaimant(pid)))
    commitState(ns)
    effs.foreach(executeEffect)

  /** Start-up: spawn `agentui.command`, once. */
  def start(loop: Ptr[WlEventLoop]): Unit =
    command.foreach { args =>
      spawn(args) match
        case Left(why) => logLine(s"[compositor] agentui.command: $why")
        case Right(pid) =>
          logLine(s"[compositor] agentui.command: spawned pid $pid: ${args.mkString(" ")}")
          child = pid
          setClaimant(pid)
          reapTimer = WaylandEventLoop.addTimer(loop, onReapTimer, null)
          WaylandEventLoop.timerUpdate(reapTimer, ReapPollMs)
    }

  private def spawn(args: List[String]): Either[String, Int] =
    Zone:
      // argv built before fork: the child only execs or _exits.
      val argv = stackalloc[CString]((args.length + 1).toUSize)
      args.zipWithIndex.foreach((a, i) => argv(i) = toCString(a))
      argv(args.length) = null
      val pid = fork()
      if pid == 0 then
        // An ignored SIGPIPE survives exec (`IpcServer.init`).
        libcSignal.signal(SIGPIPE, libcSignal.SIG_DFL)
        execvp(argv(0), argv)
        _exit(127)
      if pid < 0 then Left(s"fork failed (errno ${errno.errno})") else Right(pid)

  private val onReapTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (_data: Ptr[Byte]) =>
      if child > 0 then
        val status = stackalloc[CInt]()
        if waitpid(child, status, WNOHANG) == child then
          logLine(s"[compositor] agentui.command: pid $child exited (wait status ${!status}); not restarted")
          child = -1
          setClaimant(NoClaimant)
        else WaylandEventLoop.timerUpdate(reapTimer, ReapPollMs)
      0

  /** Compositor shutdown: as `AgentSupervisor`, reaped if it went at once. */
  def shutdown(): Unit =
    if child > 0 then
      logLine(s"[compositor] agentui.command: SIGTERM to pid $child")
      kill(child, libcSignal.SIGTERM)
      waitpid(child, null, WNOHANG)
      child = -1

  /**
   * A toplevel is about to map and the slot is empty, with no `agentui.command`:
   * the sidecar may have (re)started, so the file is read now. Any file not
   * accepted drops the earlier claimant: the pid it named may no longer be the
   * sidecar's.
   */
  def readPidFile(): Unit =
    if command.isEmpty && wm.scratch.window.isEmpty then
      val runtimeDir = Option(stdlib.getenv(c"XDG_RUNTIME_DIR")).map(fromCString(_))
      ScratchSidecar.pidFilePath(runtimeDir).foreach { path =>
        pidFromFile(path) match
          case Some(pid) => if !wm.scratch.claimant.contains(pid) then setClaimant(pid)
          case None      => if wm.scratch.claimant.exists(_ != NoClaimant) then setClaimant(NoClaimant)
      }

  private def pidFromFile(path: String): Option[Int] =
    Zone {
      val st = alloc[stat.stat]()
      if stat.lstat(toCString(path), st) != 0 then
        if errno.errno != ENOENT then logLine(s"[compositor] warning: cannot stat $path (errno ${errno.errno}); ignored")
        None
      else
        ScratchSidecar.pidFileProblem(path, st.st_uid.toInt, st.st_mode.toInt, getuid().toInt) match
          case Some(why) =>
            logLine(s"[compositor] warning: $why; ignored")
            None
          case None =>
            readBounded(path).flatMap(ScratchSidecar.parsePid) match
              case None =>
                logLine(s"[compositor] warning: $path holds no pid; ignored")
                None
              case pid => pid
    }

  private def readBounded(path: String): Option[String] =
    try
      val bytes = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path))
      if bytes.length > ScratchSidecar.MaxPidFileBytes then None else Some(new String(bytes, "UTF-8"))
    catch case _: java.io.IOException => None
