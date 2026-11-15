package compositor

import java.io.File

import scala.scalanative.unsafe.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.*

import core.input.InputEvent
import core.launcher.PathWalk
import core.state.{EventHandler, InputHandler}
import kyo.Frame

/**
 * Enumerate executables on `$PATH` for the launcher. A plain
 * directory scan via `java.io.File` — no FFI, no external tool — per the
 * ticket's constraint.
 *
 * The scan runs in `PathWalk` steps on a 1 ms wl timer, so each fd
 * gets a turn between steps. Not a wl idle source: `wl_event_loop_dispatch_idle`
 * runs until the idle list is empty, so an idle source that adds itself again
 * gives no fd a turn.
 */
private[compositor] object PathScan:
  import Server.*

  private val StepDelayMs = 1

  private var walk: PathWalk[File] = null
  private var timer: Ptr[WlEventSource] = null

  /** A new open: from the first directory, whatever an earlier scan reached. */
  def start(path: String): Unit =
    walk = PathWalk.start(path)
    if timer == null then
      timer = WaylandEventLoop.addTimer(wl_display_get_event_loop(display), onTimer, null)
    WaylandEventLoop.timerUpdate(timer, StepDelayMs)

  /** The launcher closed: the scan ends and the timer is disarmed. */
  def stop(): Unit =
    walk = null
    if timer != null then WaylandEventLoop.timerUpdate(timer, 0)

  private def list(dir: String): IndexedSeq[File] =
    Option(new File(dir).listFiles()).fold(IndexedSeq.empty[File])(_.toIndexedSeq)

  /** A regular file with the execute bit. Missing or unreadable entries are skipped silently. */
  private def accept(f: File): Option[String] =
    Option.when(f.isFile && f.canExecute)(f.getName)

  /**
   * The names so far go through the pipeline; the completion on the screen
   * follows a new match. `complete` marks the delivery that ends
   * the walk — the one a pending submit waits for.
   */
  private def deliver(names: Vector[String], complete: Boolean): Unit =
    val before = wm.launcherMatch
    val (ns, effs, _) = EventHandler.run(config, wm)(
      InputHandler.handle(InputEvent.LauncherCandidates(names, complete))
    )
    commitState(ns)
    effs.foreach(Effects.executeEffect)
    if wm.launcherMatch != before then wm.launcherText.foreach(Launcher.updateLauncherWidget)

  private val onTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (_data: Ptr[Byte]) =>
      if walk != null then
        val st = walk.step(list, accept)
        walk = st.walk
        // `walk.done` here also catches an empty `$PATH`: `dirEnded` is false
        // (there was no directory to end), but the walk is already done.
        val complete = walk.done
        if st.dirEnded || complete then deliver(walk.names, complete)
        // `deliver` runs effects, and a stop in them ends the scan here.
        if walk != null then
          if walk.done then
            Log.logLine(s"[launcher] path scan: ${walk.names.length} names")
            walk = null
          else WaylandEventLoop.timerUpdate(timer, StepDelayMs)
      0
