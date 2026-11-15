package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{stdlib, stdio, string}
import scala.scalanative.unsigned.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.*
import compositor.ffi.Wlroots.*
import compositor.ffi.Helpers.*

import core.windows.{Decoration, StackLayer}
import core.state.{CompositorConfig, IdleHandler}
import core.config.CursorConfig
import core.log.LogLevel

import scala.scalanative.posix.stdlib.setenv

object Main:
  import Server.*
  import Listeners.listen
  import Log.*

  def main(args: Array[String]): Unit =
    stdio.fprintf(stdio.stderr, c"[compositor] starting...\n")

    val termEnv = stdlib.getenv(c"COMPOSITOR_TERM")
    if termEnv != null && string.strlen(termEnv).toInt > 0 then
      config = config.copy(terminalCmd = fromCString(termEnv))

    // Super+L runs COMPOSITOR_LOCK_CMD (default `swaylock -f -c 000000`).
    config = config.copy(lockCmd = CompositorConfig.lockCmdFromEnv(
      Option(stdlib.getenv(c"COMPOSITOR_LOCK_CMD")).map(fromCString(_))))

    // Idle auto-lock: COMPOSITOR_IDLE_SECONDS seconds of no input → exit to login.
    // Saturating clamp: IdleHandler.timeoutMs instead of the old
    // seconds-times-1000 multiply, which overflows Long for a huge seconds
    // value (negative ms = idle lock off).
    val idleEnv = stdlib.getenv(c"COMPOSITOR_IDLE_SECONDS")
    if idleEnv != null then
      IdleHandler.parseSeconds(fromCString(idleEnv)).foreach { secs =>
        if secs > 0 then config = config.copy(idleTimeoutMs = IdleHandler.timeoutMs(secs))
      }

    // Screen-off (DPMS): COMPOSITOR_SCREEN_OFF_SECONDS of no input → power the
    // outputs off (no lock/suspend/exit). Defaults to ~7 minutes (set in
    // CompositorConfig); "0" explicitly disables, an invalid value keeps the
    // default.
    val screenOffEnv = stdlib.getenv(c"COMPOSITOR_SCREEN_OFF_SECONDS")
    if screenOffEnv != null then
      IdleHandler.parseSeconds(fromCString(screenOffEnv)).foreach { secs =>
        if secs >= 0 then config = config.copy(screenOffTimeoutMs = IdleHandler.timeoutMs(secs))
      }

    // Before any wlroots call, so WLR_LOG governs backend creation too.
    val wlrLogEnv = stdlib.getenv(c"WLR_LOG")
    helper_log_init(LogLevel.fromEnv(Option(wlrLogEnv).map(fromCString(_))).wlr)

    // Precedence env var < /etc/swc/config.json < overrides.json —
    // the file's idle, gamma, layout.masterStack and terminal keys replace
    // the env-seeded values above.
    ConfigFile.readConfig()

    display = wl_display_create()
    if display == null then fatal(c"failed to create wl_display")

    val loop = wl_display_get_event_loop(display)
    val headlessCount = initBackend(loop)
    val xdgShell = initProtocols()
    initScene()
    initCursor()
    registerGlobalListeners(xdgShell)
    val socket = startBackend(headlessCount)

    if stdlib.getenv(c"COMPOSITOR_AUTOSTART") != null then
      Processes.spawnProcess(List(config.terminalCmd))

    IpcServer.init(loop, ipcGrants)
    // After the IPC sockets, before the loop: the claimant is known before any map.
    Scratch.start(loop)
    IdleTimers.initIdleTimer(loop)
    IdleTimers.initScreenOffTimer(loop)
    // Every output, DRM and headless, is up by now.
    // Saturating clamp: screenCycleOffSeconds is any valid Long
    // from ScreenCycleConfig.parse, and multiplying it by 1000 overflows for a huge one.
    if config.startupScreenCycle then IdleTimers.screenCycle(IdleHandler.timeoutMs(config.screenCycleOffSeconds))
    initSignalHandlers(loop)
    // From here a new DRM connector's off wait is a wl timer, not a `sleep`.
    Outputs.eventLoopRunning = true
    wl_display_run(display)
    shutdown()

  /**
   * Route SIGTERM/SIGINT/SIGHUP through the event loop so they terminate the
   * display cleanly instead of killing the process outright.
   *
   * Before this, swc had no signal handling whatsoever, so `Super+Escape` was
   * the ONLY path that ran `shutdown()`. Every systemd-initiated stop —
   * `systemctl stop`/`restart`, reboot, shutdown — killed the process with the
   * default disposition, skipping the session destroy and stranding the VT in
   * VT_PROCESS. Since logind only acks a console switch for a session with a
   * live vtfd, that leaves Ctrl+Alt+Fn dead until the next reboot.
   */
  private def initSignalHandlers(loop: Ptr[WlEventLoop]): Unit =
    val fd = WaylandEventLoop.installSignalPipe()
    if fd < 0 then
      stdio.fprintf(stdio.stderr,
        c"[compositor] WARNING: could not install signal handlers\n")
    else if WaylandEventLoop.addFd(loop, fd, onSignalFd, null) == null then
      stdio.fprintf(stdio.stderr,
        c"[compositor] WARNING: could not watch the signal pipe\n")

  /** Runs on the main thread from the event loop, so it is free to do real
    * work: terminate the display, `wl_display_run` returns, `shutdown()` runs. */
  private val onSignalFd: CFuncPtr3[CInt, CUnsignedInt, Ptr[Byte], CInt] =
    (fd: CInt, _: CUnsignedInt, _: Ptr[Byte]) =>
      val signum = WaylandEventLoop.drainSignalPipe(fd)
      stdio.fprintf(stdio.stderr, c"[compositor] signal %d — terminating\n", signum)
      wl_display_terminate(display)
      0

  private def initBackend(loop: Ptr[WlEventLoop]): Int =
    val headlessEnv = stdlib.getenv(c"SWC_HEADLESS_OUTPUTS")
    val headlessCount = if headlessEnv != null then
      val s = fromCString(headlessEnv).trim
      try s.toInt catch case _: NumberFormatException => 0
    else 0

    backend = if headlessCount > 0 then
      // Headless owns no VT, so there is no session to capture.
      helper_headless_backend_create(loop)
    else
      // The second argument is an OUT-param (`struct wlr_session **`).
      // We used to pass null and drop the handle on the floor, which made it
      // structurally impossible to release the VT on exit — the compositor
      // would leave tty1 in VT_PROCESS and deadlock Ctrl+Alt+Fn switching.
      val sessionOut = stackalloc[Ptr[WlrSession]]()
      !sessionOut = null
      val b = wlr_backend_autocreate(loop, sessionOut)
      session = !sessionOut  // copy the value out; sessionOut dies with this frame
      b
    if backend == null then fatal(c"failed to create backend")

    renderer = wlr_renderer_autocreate(backend)
    if renderer == null then fatal(c"failed to create renderer")
    if !wlr_renderer_init_wl_display(renderer, display) then fatal(c"renderer init failed")

    allocator = wlr_allocator_autocreate(backend, renderer)
    if allocator == null then fatal(c"failed to create allocator")
    headlessCount

  private def initProtocols(): Ptr[WlrXdgShell] =
    wlr_compositor_create(display, 5.toUInt, renderer)
    wlr_subcompositor_create(display)
    wlr_data_device_manager_create(display)
    wlr_primary_selection_v1_device_manager_create(display)
    wlr_screencopy_manager_v1_create(display)
    wlr_gamma_control_manager_v1_create(display)
    pointerConstraints = helper_pointer_constraints_create(display)
    relativePointerMgr = helper_relative_pointer_manager_create(display)
    pointerGestures = helper_pointer_gestures_create(display)
    xdgActivation = helper_xdg_activation_create(display)
    val xdgShell = wlr_xdg_shell_create(display, 3.toUInt)
    seat = wlr_seat_create(display, c"seat0")
    outputLayout = wlr_output_layout_create(display)
    wlr_xdg_output_manager_v1_create(display, outputLayout)
    layerShell = helper_layer_shell_create(display)
    // A client that came in through a wp_security_context_v1 socket
    // (Flatpak, bwrap) does not see screencopy, gamma, layer shell, session
    // lock or virtual input; the hidden list is in wlr_helpers.c.
    if helper_security_context_init(display) != 0 then
      stdio.fprintf(stdio.stderr, c"[compositor] security context: manager create failed, sandboxed clients see every global\n")
    // Read once, like SWC_HEADLESS_OUTPUTS in initBackend.
    val virtualEnv = stdlib.getenv(c"SWC_VIRTUAL_INPUT")
    virtualInput = virtualEnv != null && fromCString(virtualEnv).trim == "1"
    if virtualInput then
      virtualKeyboardMgr = helper_virtual_keyboard_manager_create(display)
      virtualPointerMgr = helper_virtual_pointer_manager_create(display)
      // A client binds wl_keyboard/wl_pointer only once the seat offers them;
      // offered up front so a probe has them before wtype's keyboard exists.
      helper_seat_set_capabilities(seat, InputDevices.seatCapabilities)
      stdio.fprintf(stdio.stderr, c"[compositor] SWC_VIRTUAL_INPUT=1: virtual keyboard/pointer managers enabled\n")
    // `decorations: off` (default) — the global is not created at all.
    if config.decorations == Decoration.Mode.On then
      val l = Decorations.init()
      if l != null then globalListeners = l :: globalListeners
    logLine(Decoration.logLine(config.decorations))
    xdgShell

  private def initScene(): Unit =
    scene = wlr_scene_create()
    sceneOutputLayout = wlr_scene_attach_output_layout(scene, outputLayout)

    val root = helper_scene_get_tree(scene)
    // Sized to the layout by syncBackground() once outputs exist.
    bgRect = helper_scene_rect_create(root, 0, 0, 0.15f, 0.15f, 0.2f, 1.0f)

    layerTrees(0) = helper_scene_tree_create(root) // BACKGROUND
    layerTrees(1) = helper_scene_tree_create(root) // BOTTOM
    appTree       = helper_scene_tree_create(root) // application windows
    // normal < keep-on-top < fullscreen, created bottom to top.
    stackTrees = StackLayer.values.map(l => l -> helper_scene_tree_create(appTree)).toMap
    layerTrees(2) = helper_scene_tree_create(root) // TOP
    scratchTree   = helper_scene_tree_create(root) // SCRATCH, the launcher's layer, under it
    scratchHiddenTree = helper_scene_tree_create(root) // parked: a disabled tree takes no pointer and no pixels
    helper_scene_node_set_enabled(scratchHiddenTree.asInstanceOf[Ptr[WlrSceneNode]], 0)
    launcherTree  = helper_scene_tree_create(root) // LAUNCHER (above TOP, below OVERLAY)
    helper_scene_node_set_enabled(launcherTree.asInstanceOf[Ptr[WlrSceneNode]], 0)
    chatTree      = helper_scene_tree_create(root) // CHAT, the launcher's layer
    helper_scene_node_set_enabled(chatTree.asInstanceOf[Ptr[WlrSceneNode]], 0)
    Launcher.initReloadBanner(root) // RELOAD BANNER, the launcher's layer
    layerTrees(3) = helper_scene_tree_create(root) // OVERLAY
    // LOCK, above everything; raised again on every lock.
    globalListeners = SessionLock.init(root) :: globalListeners

  private def initCursor(): Unit =
    cursor = helper_cursor_create()
    helper_cursor_attach_output_layout(cursor, outputLayout)
    // The configured theme and size (`config.cursor`), exported to clients.
    ConfigFile.bootCursor()
    bootXcursor()

  /**
   * An xcursor manager for `c`, loaded at scale 2; `None` = the
   * theme is not on the search path (wlroots would silently use its built-in
   * cursors) or the load failed — nothing is left allocated.
   */
  private def createXcursor(c: CursorConfig): Option[Ptr[WlrXcursorManager]] =
    val dirs = CursorConfig.searchPath(env("XCURSOR_PATH"), env("XDG_DATA_HOME"), env("HOME"))
    if !CursorConfig.themeFound(c.theme, dirs, p => java.nio.file.Files.exists(java.nio.file.Paths.get(p))) then None
    else
      Zone {
        val mgr = helper_xcursor_manager_create(toCString(c.theme), c.size)
        if mgr == null then None
        else if !helper_xcursor_manager_load(mgr, 2.0f) then
          helper_xcursor_manager_destroy(mgr)
          None
        else Some(mgr)
      }

  private def env(name: String): Option[String] = sys.env.get(name).filter(_.nonEmpty)

  /** `XCURSOR_THEME` / `XCURSOR_SIZE` = the applied cursor, for what swc spawns next. */
  private def exportXcursor(c: CursorConfig): Unit =
    Zone {
      setenv(c"XCURSOR_THEME", toCString(c.theme), 1)
      setenv(c"XCURSOR_SIZE", toCString(c.size.toString), 1)
    }

  /** Start-up — the configured cursor, else wlroots' default theme. */
  private def bootXcursor(): Unit =
    val wanted = config.cursor
    val (mgr, applied) = createXcursor(wanted) match
      case Some(m) => (m, wanted)
      case None =>
        val fallback = CursorConfig.default.copy(size = wanted.size)
        logLine(CursorConfig.notLoadedLine(wanted.theme, fallback))
        (createXcursor(fallback).getOrElse(fatal(c"failed to create the default xcursor manager")), fallback)
    xcursorMgr = mgr
    config = config.copy(cursor = applied)
    exportXcursor(applied)
    helper_xcursor_manager_set_cursor_image(xcursorMgr, c"default", cursor)

  /**
   * `reload-config` — a changed theme or size replaces the manager
   * (create, load, set `default` unless a client's own cursor image is shown,
   * destroy the old one). `wlr_cursor_set_surface` already dropped the
   * cursor's reference to the old manager, so destroying it then is safe.
   * `false` = the theme did not load; the running cursor stays.
   */
  def reloadXcursor(wanted: CursorConfig): Boolean =
    val running = config.cursor
    wanted == running ||
      (createXcursor(wanted) match
        case None =>
          logLine(CursorConfig.notLoadedLine(wanted.theme, running))
          false
        case Some(mgr) =>
          val old = xcursorMgr
          xcursorMgr = mgr
          if !clientCursor then helper_xcursor_manager_set_cursor_image(xcursorMgr, c"default", cursor)
          helper_xcursor_manager_destroy(old)
          config = config.copy(cursor = wanted)
          exportXcursor(wanted)
          logLine(CursorConfig.reloadLine(running, wanted))
          true)

  private def registerGlobalListeners(xdgShell: Ptr[WlrXdgShell]): Unit =
    globalListeners = globalListeners ++ List(
      listen(helper_backend_get_new_output(backend), Outputs.onNewOutput),
      listen(helper_backend_get_new_input(backend), InputDevices.onNewInput),
      listen(helper_xdg_shell_get_new_toplevel(xdgShell), Toplevels.onNewToplevel),
      listen(helper_xdg_shell_get_new_popup(xdgShell), Popups.onNewPopup),
      listen(helper_layer_shell_get_new_surface(layerShell), LayerShell.onNewLayerSurface),
      listen(helper_xdg_activation_get_request_activate(xdgActivation), Toplevels.onRequestActivate),
      listen(helper_cursor_get_motion(cursor), Pointer.onCursorMotion),
      listen(helper_cursor_get_motion_absolute(cursor), Pointer.onCursorMotionAbsolute),
      listen(helper_cursor_get_button(cursor), Pointer.onCursorButton),
      listen(helper_cursor_get_axis(cursor), Pointer.onCursorAxis),
      listen(helper_cursor_get_frame(cursor), Pointer.onCursorFrame),
      listen(helper_cursor_get_swipe_begin(cursor), Pointer.onSwipeBegin),
      listen(helper_cursor_get_swipe_update(cursor), Pointer.onSwipeUpdate),
      listen(helper_cursor_get_swipe_end(cursor), Pointer.onSwipeEnd),
      listen(helper_cursor_get_pinch_begin(cursor), Pointer.onPinchBegin),
      listen(helper_cursor_get_pinch_update(cursor), Pointer.onPinchUpdate),
      listen(helper_cursor_get_pinch_end(cursor), Pointer.onPinchEnd),
      listen(helper_cursor_get_hold_begin(cursor), Pointer.onHoldBegin),
      listen(helper_cursor_get_hold_end(cursor), Pointer.onHoldEnd),
      listen(helper_seat_get_request_set_cursor(seat), Pointer.onRequestSetCursor),
      listen(helper_seat_get_request_set_selection(seat), Pointer.onRequestSetSelection),
      listen(helper_seat_get_request_set_primary_selection(seat), Pointer.onRequestSetPrimarySelection),
      listen(helper_seat_get_start_drag(seat), Pointer.onStartDrag),
      listen(helper_pointer_constraints_get_new_constraint(pointerConstraints), Pointer.onNewConstraint)
    )
    if virtualInput then
      globalListeners = globalListeners ++ List(
        listen(helper_virtual_keyboard_manager_get_new(virtualKeyboardMgr), InputDevices.onNewVirtualKeyboard),
        listen(helper_virtual_pointer_manager_get_new(virtualPointerMgr), InputDevices.onNewVirtualPointer)
      )

  private def startBackend(headlessCount: Int): CString =
    val socket = wl_display_add_socket_auto(display)
    if socket == null then fatal(c"failed to add socket")

    if !wlr_backend_start(backend) then fatal(c"failed to start backend")
    setenv(c"WAYLAND_DISPLAY", socket, 1)

    if headlessCount > 0 then
      for _ <- 1 to headlessCount do
        helper_headless_add_output(backend, 1920.toUInt, 1080.toUInt)

    stdio.fprintf(stdio.stderr, c"[compositor] running on WAYLAND_DISPLAY=%s\n", socket)
    stdio.fprintf(stdio.stderr, c"[compositor] keybindings:\n")
    stdio.fprintf(stdio.stderr, c"[compositor]   Super+Return  = launch terminal\n")
    stdio.fprintf(stdio.stderr, c"[compositor]   Super+Shift+C = close focused window\n")
    stdio.fprintf(stdio.stderr, c"[compositor]   Super+Shift+Q = exit compositor\n")
    socket

  private def shutdown(): Unit =
    IpcServer.shutdown()
    AgentSupervisor.shutdown()
    Scratch.shutdown()
    Processes.shutdown()
    stdio.fprintf(stdio.stderr, c"[compositor] shutting down — closing %d windows, %d layer surfaces\n",
      ptrMap.size, LayerShell.layerSurfaceCtxs.size)
    ptrMap.values.foreach(helper_xdg_toplevel_send_close)
    LayerShell.layerSurfaceCtxs.foreach(ctx => helper_layer_surface_close(ctx.layerSurface))
    // Drop the per-output listeners BEFORE the backend tears its
    // outputs down. `onOutputDestroy` is not a cleanup-only handler — it runs
    // the full domain pipeline and emits ClearKeyboardFocus/Retile effects that
    // dereference `seat` and `outputLayout`. During teardown those are already
    // freed (wl_display_destroy frees display-owned globals first, and only
    // then destroys the loop that tears down the backend), so letting it fire
    // is a use-after-free. Removing the listeners here makes it a no-op.
    outputCtxs.foreach(_.listeners.foreach(Listeners.remove))
    SessionLock.shutdown()
    globalListeners.foreach(Listeners.remove)
    keyboards.foreach((_, ls) => ls.foreach(Listeners.remove))
    wl_display_flush_clients(display)
    wl_display_destroy_clients(display)
    // Destroy backend and session EXPLICITLY, and in this order,
    // while the seat/layout/scene they may touch are still alive. Relying on
    // wl_display_destroy's loop-destroy listeners to do it runs them after the
    // globals are gone. wlr_session_destroy is the call that ultimately reaches
    // libseat_close_seat -> logind ReleaseControl -> VT_SETMODE {VT_AUTO};
    // without it the VT stays in VT_PROCESS and console switching deadlocks.
    // Both destroys unlink their own loop-destroy listeners upstream, so the
    // wl_display_destroy below is not a double-destroy.
    // Allocator and renderer go first, as in wlroots 0.19.3 tinywl
    // (allocator, renderer, backend, display). The renderer owns the wlr_egl;
    // never destroying it left its EGL context alive past the backend/session
    // teardown (EGL_BAD_DISPLAY on exit). Compositor, scene buffers and output
    // cursors listen to the renderer's destroy signal and drop their textures.
    if allocator != null then wlr_allocator_destroy(allocator)
    allocator = null
    if renderer != null then wlr_renderer_destroy(renderer)
    renderer = null
    if backend != null then wlr_backend_destroy(backend)
    if session != null then wlr_session_destroy(session)
    wl_display_destroy(display)

  /** Switch VT through the libseat session; no session = no-op. */
  def changeVt(vt: Int): Unit =
    if session == null then logLine(s"change-vt $vt: no session (headless/nested), ignored")
    else if !wlr_session_change_vt(session, vt.toUInt) then logLine(s"change-vt $vt: wlr_session_change_vt failed")
    else logLine(s"change-vt $vt")

