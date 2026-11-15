package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio
import scala.scalanative.unsigned.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.wl_display_get_event_loop
import compositor.ffi.Wlroots.*
import compositor.ffi.Helpers.*

import core.input.InputEvent
import core.state.{EventHandler, InputHandler}
import core.output.{Background, CommitLog, ConfigReload, ModeSelect, OutputConfig, OutputId}
import kyo.Frame

import scala.scalanative.posix.unistd.sleep

private[compositor] object Outputs:
  import Server.*
  import Listeners.listen
  import Log.*
  import Effects.executeEffect

  /**
   * Power all outputs on or off (DPMS) by committing an enabled/disabled output
   * state. Re-enabling commits what a reload would for that output:
   * the configured mode, and transform and scale where they differ from the
   * file (a reload while off commits nothing, `ConfigFile.reapplyOutput`). The
   * core then gets the sizes and the layer surfaces their exclusive zones, as in
   * `ConfigFile.reloadConfig`; the normal frame loop repaints the scene (same
   * path as initial output bring-up in `onNewOutput`). This only toggles panel
   * power: it does not lock or suspend. Every caller has committed `wm` first.
   */
  def setOutputsEnabled(enabled: Boolean): Unit =
    val committed = outputPtrMap.values.toList.map { output =>
      val state = helper_output_state_create()
      helper_output_state_set_enabled(state, if enabled then 1 else 0)
      if enabled then
        val mode = configuredMode(output)
        if mode != null then helper_output_state_set_mode(state, mode)
        val commit = ConfigReload.powerOn(
          OutputConfig.Transform.fromWlOutputTransform(helper_output_get_transform(output)),
          helper_output_get_scale(output),
          outputConfigs.get(fromCString(helper_output_get_name(output))))
        commit.transform.foreach(t => helper_output_state_set_transform(state, OutputConfig.Transform.wlOutputTransform(t)))
        commit.scale.foreach(s => helper_output_state_set_scale(state, s.toFloat))
      val ok = commitLogged(output, state)
      helper_output_state_destroy(state)
      // The value may have moved while the output was off; 1.0 is
      // applied too, so a reset during that time still reaches it. Powering
      // on is not a reload's reply, so the outcome is logged only (above).
      if enabled then
        val _ = setGamma(output, wm.gammaFactor)
      ok
    }
    if enabled && committed.contains(true) then
      syncOutputGeometry()
      LayerShell.arrangeAllLayers()

  /** Commit `state` and print one `CommitLog.commitLine`. */
  def commitLogged(output: Ptr[WlrOutput], state: Ptr[WlrOutputState]): Boolean =
    val info = stackalloc[CInt](4)
    val hasMode = helper_output_state_info(output, state, info) != 0
    val ok = helper_output_commit_state(output, state) != 0
    val mode = if hasMode then Some(CommitLog.Mode(info(1), info(2), info(3))) else None
    logLine(CommitLog.commitLine(fromCString(helper_output_get_name(output)), info(0) != 0, mode, ok))
    ok

  // ── Gamma control ───────────────────────────────────────────────────

  /**
   * Apply `factor` to one output, one `gamma:` journal line naming
   * it. A headless output's gamma LUT size is 0 (`wlr_helpers.c`), so the
   * commit never happens and the line reads `failed` — this is a
   * diagnostic only, not a retried condition; the `Boolean` serves
   * to name the output in a reload's reply.
   */
  def setGamma(output: Ptr[WlrOutput], factor: Float): Boolean =
    val name = fromCString(helper_output_get_name(output))
    val ok = helper_output_set_gamma_brightness(output, factor)
    if ok != 0 then logLine(f"[compositor] gamma: $name $factor%.1f")
    else logLine(s"[compositor] gamma: $name failed")
    ok != 0

  /**
   * The names of the outputs that are on and failed. An output
   * that is off gets no attempt: `setOutputsEnabled(true)` applies the
   * value at power-on, so it is no item either.
   */
  def setGammaAllOutputs(factor: Float): List[String] =
    outputPtrMap.values.toList.filter(helper_output_get_enabled(_) != 0).flatMap { output =>
      Option.unless(setGamma(output, factor))(fromCString(helper_output_get_name(output)))
    }

  // ── Output helpers ──────────────────────────────────────────────────

  /** Look up OutputId from a wlroots output pointer. */
  def outputIdFromPtr(output: Ptr[WlrOutput]): Option[OutputId] =
    if output == null then None
    else
      val name = helper_output_get_name(output)
      if name != null then Some(OutputId(fromCString(name))) else None

  /** Look up OutputId at cursor position. */
  def outputIdAtCursor: Option[OutputId] =
    val out = helper_output_layout_output_at(outputLayout,
      helper_cursor_get_x(cursor), helper_cursor_get_y(cursor))
    outputIdFromPtr(out).orElse(wm.outputOrder.headOption)

  // ── Output handling ─────────────────────────────────────────────────

  /** Modes read from an output's list when matching a configured mode. */
  private val MaxModes = 128

  /**
   * The configured mode of `output` (`ModeSelect` over its mode
   * list), else the preferred mode. Null when the output lists no modes
   * (headless), as `wlr_output_preferred_mode` returns.
   */
  def configuredMode(output: Ptr[WlrOutput]): Ptr[WlrOutputMode] =
    val name = fromCString(helper_output_get_name(output))
    ModeSelect.choose(listedModes(output), outputConfigs.get(name).flatMap(_.mode)) match
      case ModeSelect.Choice.Listed(i) => helper_output_mode_at(output, i)
      case ModeSelect.Choice.Preferred(warning) =>
        warning.foreach(w => logLine(s"[compositor] output $name: $w"))
        helper_output_get_preferred_mode(output)

  /** `output`'s mode list as `(width, height, refresh mHz)`. */
  def listedModes(output: Ptr[WlrOutput]): List[(Int, Int, Int)] =
    val buf = stackalloc[CInt]((MaxModes * 3).toUSize)
    val n = helper_output_modes(output, buf, MaxModes)
    List.tabulate(n)(i => (buf(i * 3), buf(i * 3 + 1), buf(i * 3 + 2)))

  /** How long a DRM connector stays off at bring-up before it is enabled. */
  private val BringUpOffSeconds = 1

  /**
   * Set by `Main` just before `wl_display_run`. Before it, a DRM
   * connector's off wait is a `sleep` (no client is connected yet, and the
   * start-up screen cycle needs every output up); after it, a wl timer, so a
   * connector plugged into a running session stops no frame, input or IPC.
   */
  var eventLoopRunning: Boolean = false

  /** A connector in its off wait — its timer and its destroy listener. */
  private final class PendingBringUp(var timer: Ptr[WlEventSource], var destroyListener: Ptr[Byte])

  /**
   * Connectors in their off wait, by output. Such an output is in no
   * bridge map and not in the core, so `reload-config`, `setOutputsEnabled`
   * and `get-status` do not see it.
   */
  private var pendingBringUps: Map[Ptr[WlrOutput], PendingBringUp] = Map.empty

  val onNewOutput: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val output = data.asInstanceOf[Ptr[WlrOutput]]
      val name = helper_output_get_name(output)
      stdio.fprintf(stdio.stderr, c"[compositor] new output: %s\n", name)

      helper_output_init_render(output, allocator, renderer)

      // wlroots adopts the CRTC fbcon left lit, and an enable commit
      // with fbcon's mode is no full modeset on nouveau's legacy path: the HDMI
      // encoder (and its SCDC scrambling) is never re-enabled and an HDMI 2.0
      // sink stays dark. Turn the connector off first, as a DPMS cycle does,
      // and give the sink time to notice the lost link.
      if helper_output_is_drm(output) != 0 then
        val off = helper_output_state_create()
        helper_output_state_set_enabled(off, 0)
        commitLogged(output, off)
        helper_output_state_destroy(off)
        if eventLoopRunning then
          // The same wait on a wl timer, one per connector, so two
          // connectors in one event wait side by side. The destroy listener
          // goes on first: an output gone during the wait takes its timer along.
          val pending = new PendingBringUp(null, null)
          pending.destroyListener = listen(helper_output_get_destroy(output), onPendingOutputDestroy)
          pending.timer = WaylandEventLoop.addTimer(wl_display_get_event_loop(display), onBringUpTimer,
            output.asInstanceOf[Ptr[Byte]])
          pendingBringUps = pendingBringUps + (output -> pending)
          val _ = WaylandEventLoop.timerUpdate(pending.timer, BringUpOffSeconds * 1000)
        else
          val _ = sleep(BringUpOffSeconds.toUInt)
          finishBringUp(output)
      else finishBringUp(output)

  /** The off wait is over — remove its timer and listener, then bring the output up. */
  private val onBringUpTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (data: Ptr[Byte]) =>
      val output = data.asInstanceOf[Ptr[WlrOutput]]
      pendingBringUps.get(output).foreach { pending =>
        pendingBringUps = pendingBringUps - output
        val _ = WaylandEventLoop.removeSource(pending.timer)
        Listeners.remove(pending.destroyListener)
        finishBringUp(output)
      }
      0

  /** An output destroyed in its off wait: no bring-up, no map entry left. */
  private val onPendingOutputDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val output = data.asInstanceOf[Ptr[WlrOutput]]
      pendingBringUps.get(output).foreach { pending =>
        pendingBringUps = pendingBringUps - output
        val _ = WaylandEventLoop.removeSource(pending.timer)
        Listeners.remove(pending.destroyListener)
        stdio.fprintf(stdio.stderr, c"[compositor] output destroyed during bring-up: %s\n",
          helper_output_get_name(output))
      }

  /**
   * Bring-up after the off wait: the enable commit with
   * mode, transform and scale, gamma, then placement (mirror or normal), the
   * bridge maps, the core and the listeners.
   */
  private def finishBringUp(output: Ptr[WlrOutput]): Unit =
      val name = helper_output_get_name(output)
      val state = helper_output_state_create()
      helper_output_state_set_enabled(state, 1)
      val mode = configuredMode(output)
      if mode != null then helper_output_state_set_mode(state, mode)
      // Transform on the first commit, so placement below and the
      // core see the rotated size.
      outputConfigs.get(fromCString(name)).flatMap(_.transform).foreach { t =>
        helper_output_state_set_transform(state, OutputConfig.Transform.wlOutputTransform(t))
      }
      // Scale before the first commit, so effectiveSize below (and the
      // core's OutputAdded) already see the scaled size.
      outputConfigs.get(fromCString(name)).flatMap(_.scale).foreach { s =>
        helper_output_state_set_scale(state, s.toFloat)
      }
      commitLogged(output, state)
      helper_output_state_destroy(state)
      // `readConfig` (and its `gamma` key) runs before the backend
      // starts, so `wm.gammaFactor` already holds the file's value here —
      // bring-up covers boot, and a mirror output (below) gets it too.
      if wm.gammaFactor != 1.0f then setGamma(output, wm.gammaFactor)
      val nameStr = fromCString(name)
      val (w, h) = effectiveSize(output)
      logLine(CommitLog.stateLine(nameStr, helper_output_get_enabled(output) != 0, w, h))

      // `mirror = "<connector>"` — a second scene output at the
      // source output's layout position, no workspaces of its own. `src`
      // absent (not present yet) falls through to the normal path below,
      // with a warning; it is never retroactively mirrored.
      val cfgForThis = outputConfigs.get(nameStr)
      val mirrorSource = cfgForThis.flatMap(_.mirror)
      val mirrorSourceOutput = mirrorSource.flatMap(src => outputPtrMap.get(OutputId(src)))
      mirrorSource match
        case Some(src) if mirrorSourceOutput.isEmpty =>
          logLine(s"[compositor] mirror source $src not present, placing $nameStr as a normal output")
        case _ => ()

      mirrorSourceOutput match
        case Some(srcOutput) =>
          // An auto entry never becomes a reconfigure boundary and never
          // moves an earlier auto-placed output (unlike a fixed
          // `wlr_output_layout_add`); the mirror's `wl_output` still needs
          // *some* `wlr_output_layout` entry, or `wlr_xdg_output_manager_v1`
          // asserts on the first client `get_xdg_output`. The scene output's
          // rendered position is set directly at the source's current
          // layout position instead of going through `sceneOutputLayout`.
          val _ = helper_output_layout_add_auto(outputLayout, output)
          val sceneOutput = helper_scene_output_create(scene, output)
          val sx = helper_output_layout_get_x(outputLayout, srcOutput)
          val sy = helper_output_layout_get_y(outputLayout, srcOutput)
          helper_scene_output_set_position(sceneOutput, sx, sy)
          val oid = OutputId(nameStr)
          logLine(s"[compositor] output $nameStr mirrors ${mirrorSource.get} at $sx,$sy; no workspaces")
          mirrors = mirrors + nameStr

          outputPtrMap = outputPtrMap + (oid -> output)
          val octx = new OutputCtx(output, oid)
          outputCtxs = outputCtxs :+ octx

          octx.listeners = List(
            listen(helper_output_get_frame(output), onOutputFrame),
            listen(helper_output_get_request_state(output), onOutputRequestState),
            listen(helper_output_get_destroy(output), onOutputDestroy)
          )

        case None =>
          val layoutOutput = cfgForThis.flatMap(_.position) match
            case Some((x, y)) => helper_output_layout_add(outputLayout, output, x, y)
            case None         => helper_output_layout_add_auto(outputLayout, output)
          val sceneOutput = helper_scene_output_create(scene, output)
          helper_scene_output_layout_add_output(sceneOutputLayout, layoutOutput, sceneOutput)

          val lx = helper_output_layout_get_x(outputLayout, output)
          val ly = helper_output_layout_get_y(outputLayout, output)
          val oid = OutputId(nameStr)
          logLine(s"[compositor] output $nameStr at $lx,$ly")
          syncOutputGeometry()

          // Register in FFI bridge maps
          outputPtrMap = outputPtrMap + (oid -> output)
          val octx = new OutputCtx(output, oid)
          outputCtxs = outputCtxs :+ octx

          // Register in pure state (creates 9 workspaces, auto-focuses if first)
          val (ns, effs, _) = EventHandler.run(config, wm)(
            InputHandler.handle(InputEvent.OutputAdded(oid, w, h, lx, ly))
          )
          commitState(ns)
          syncBackground()
          SessionLock.syncCovers() // A new output while locked is covered at once

          LayerShell.arrangeAllLayers()
          effs.foreach(executeEffect)
          Tiling.retileOutput(oid)

          octx.listeners = List(
            listen(helper_output_get_frame(output), onOutputFrame),
            listen(helper_output_get_request_state(output), onOutputRequestState),
            listen(helper_output_get_destroy(output), onOutputDestroy)
          )
      ()

  /**
   * Push the layout's current position of every known output to the core.
   * wlroots re-places all auto-configured outputs to the right of the
   * rightmost fixed one on every layout change (`output_layout_reconfigure`),
   * so a fixed `wlr_output_layout_add` can move outputs added earlier.
   */
  def syncOutputGeometry(): Unit =
    // A mirror was never announced with OutputAdded, so the core
    // has no entry for it — skip it here too (no OutputGeometryChanged for
    // an output the core never saw).
    for (oid, output) <- outputPtrMap if !mirrors.contains(OutputId.value(oid)) do
      val lx = helper_output_layout_get_x(outputLayout, output)
      val ly = helper_output_layout_get_y(outputLayout, output)
      if wm.outputs.get(oid).exists(o => (o.layoutX, o.layoutY) != (lx, ly)) then
        logLine(s"[compositor] output ${OutputId.value(oid)} moved to $lx,$ly")
      val (w, h) = effectiveSize(output)
      val (ns, effs, _) = EventHandler.run(config, wm)(
        InputHandler.handle(InputEvent.OutputGeometryChanged(oid, w, h, lx, ly))
      )
      commitState(ns)
      effs.foreach(executeEffect)
    syncBackground()
    SessionLock.syncCovers()

  /**
   * Stretch the background rect over the layout's bounding box, so
   * an output placed anywhere (beast's eDP-1 at x 6000..9840) shows it.
   */
  private def syncBackground(): Unit =
    val bg = Background.layoutBounds(wm.outputs.values)
    helper_scene_node_set_position(bgRect.asInstanceOf[Ptr[WlrSceneNode]], bg.x, bg.y)
    helper_scene_rect_set_size(bgRect, bg.w, bg.h)
    logLine(s"[compositor] background ${bg.x},${bg.y} ${bg.w}x${bg.h}")

  /** The output's size in layout coordinates (transform and scale applied). */
  private[compositor] def effectiveSize(output: Ptr[WlrOutput]): (Int, Int) =
    val wh = stackalloc[CInt](2)
    helper_output_effective_resolution(output, wh, wh + 1)
    (wh(0), wh(1))

  private val onOutputDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val output = data.asInstanceOf[Ptr[WlrOutput]]
      outputIdFromPtr(output).foreach { oid =>
        stdio.fprintf(stdio.stderr, c"[compositor] output destroyed: %s\n",
          helper_output_get_name(output))
        val name = OutputId.value(oid)
        if mirrors.contains(name) then
          // The core never saw this output (no OutputAdded), so no
          // OutputRemoved either; the mirror source's own removal, if any,
          // leaves this output's scene position exactly where it was.
          mirrors = mirrors - name
        else
          // Remove from pure state (reassigns windows to remaining outputs)
          val (ns, effs, _) = EventHandler.run(config, wm)(
            InputHandler.handle(InputEvent.OutputRemoved(oid))
          )
          commitState(ns)
          effs.foreach(executeEffect)
          syncBackground()
          SessionLock.syncCovers()
        // Clean up listeners and FFI bridge maps
        outputCtxs.find(_.id == oid).foreach(_.listeners.foreach(Listeners.remove))
        outputPtrMap = outputPtrMap - oid
        outputCtxs = outputCtxs.filterNot(_.id == oid)
      }

  private val onOutputFrame: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val output = data.asInstanceOf[Ptr[WlrOutput]]
      val sceneOutput = helper_scene_get_output(scene, output)
      if sceneOutput != null then
        // Focus cues first (a focus change marks the two bars it shades).
        FocusCues.flush()
        // Coalesced title-bar redraws, once per frame.
        Decorations.flush()
        // At most one chat raster per frame.
        Launcher.flushChat()
        // As `wlr_scene_output_commit` does, no build and no commit
        // when `wlr_scene_output_needs_frame` is false (after the flushes,
        // which add damage); a commit gives the next frame event on DRM.
        if helper_scene_output_needs_frame(sceneOutput) then
          commitFrame(output, sceneOutput)
        helper_scene_output_send_frame_done(sceneOutput)

  private def commitFrame(output: Ptr[WlrOutput], sceneOutput: Ptr[WlrSceneOutput]): Unit =
    val state = helper_output_state_create()
    if helper_scene_output_build_state(sceneOutput, state, null) then
      val ok = helper_output_commit_state(output, state) != 0
      outputCtxs.find(_.output == output).foreach { octx =>
        val (n, line) = CommitLog.frameCommit(OutputId.value(octx.id), octx.frameCommitFailures, ok)
        octx.frameCommitFailures = n
        line.foreach(logLine)
      }
    helper_output_state_destroy(state)

  private val onOutputRequestState: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val output = helper_output_event_request_state_get_output(data)
      val state = helper_output_event_request_state_get_state(data)
      val _ = commitLogged(output, state)
