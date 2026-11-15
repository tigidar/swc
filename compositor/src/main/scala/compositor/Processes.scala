package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{signal as libcSignal, stdio}
import scala.scalanative.unsigned.*

import scala.scalanative.posix.signal.SIGPIPE
import scala.scalanative.posix.unistd.{fork, execvp, _exit}
import scala.scalanative.posix.sys.wait.{waitpid, WNOHANG}

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.wl_display_get_event_loop

private[compositor] object Processes:
  import Server.display

  /**
   * The middle processes not yet reaped. `spawnProcess` runs on the
   * event loop, and the middle process exits only after its own `fork()` of
   * the whole compositor; a blocking `waitpid` stalled the loop for that
   * (median 3 ms in the VM). One `WNOHANG` try at spawn, then this wl timer
   * every 10 ms while the set is non-empty — the `Scratch.scala` reap pattern.
   */
  private val ReapPollMs = 10
  private var pending: Set[Int] = Set.empty
  private var reapTimer: Ptr[WlEventSource] = null

  /**
   * The middle processes of session-end spawns (`agent.wipeCommand`),
   * each of which exits only once its child has. `shutdown` waits for them, at
   * most `SessionEndWaitMs`: past our exit, `compositor.service`'s cgroup is
   * torn down and takes a `systemctl --user restart --no-block` with it before
   * it has queued its job.
   */
  private val SessionEndWaitMs = 1000
  private var sessionEnd: Set[Int] = Set.empty

  /**
   * Double fork, so a spawned client is never our child. The middle
   * process forks the client and exits at once; we reap it (off the
   * loop, `pending`), and the client is re-parented to init (or the nearest
   * subreaper), which reaps it — no `<defunct>` terminals for the session's
   * lifetime. Chosen over `SIGCHLD = SIG_IGN` / `SA_NOCLDWAIT`: those are
   * process-wide, would break any `waitpid` inside wlroots (Xwayland, for
   * one), and an ignored SIGCHLD is inherited across exec, which breaks
   * clients that wait on their own children.
   */
  def spawnProcess(args: List[String]): Unit =
    stdio.fprintf(stdio.stderr, c"[compositor] spawning process\n")
    spawn(args, awaitChild = false).foreach(_ => ())

  /**
   * `spawnProcess` for a session-end process. The middle process
   * waits for the client before it exits, off our loop; `shutdown` then waits
   * (bounded) for the middle process, so the client outlives our exit.
   */
  def spawnSessionEnd(args: List[String]): Unit =
    stdio.fprintf(stdio.stderr, c"[compositor] spawning session-end process\n")
    spawn(args, awaitChild = true).foreach(pid => sessionEnd += pid)

  /** The middle process's pid while it is still to be reaped. */
  private def spawn(args: List[String], awaitChild: Boolean): Option[Int] =
    Zone:
      // argv built before fork: the children only exec or _exit.
      val argc = args.length
      val argv = stackalloc[CString]((argc + 1).toUSize)
      args.zipWithIndex.foreach { case (arg, i) =>
        argv(i) = toCString(arg)
      }
      argv(argc) = null
      val pid = fork()
      if pid == 0 then
        val client = fork()
        if client == 0 then
          // An ignored SIGPIPE survives exec (`IpcServer.init`); the spawned
          // process gets the default back, as `Scratch.scala` does.
          libcSignal.signal(SIGPIPE, libcSignal.SIG_DFL)
          execvp(argv(0), argv)
          _exit(127)
        if awaitChild && client > 0 then waitpid(client, null, 0)
        _exit(0)
        None
      else if pid > 0 then
        // 0: still running; pid: reaped; -1 (ECHILD): nothing left to wait on.
        if waitpid(pid, null, WNOHANG) == 0 then
          pending += pid
          armReap()
          Some(pid)
        else None
      else
        stdio.fprintf(stdio.stderr, c"[compositor] spawn: fork failed\n")
        None

  private def armReap(): Unit =
    if reapTimer == null then
      reapTimer = WaylandEventLoop.addTimer(wl_display_get_event_loop(display), onReapTimer, null)
    WaylandEventLoop.timerUpdate(reapTimer, ReapPollMs)

  /** Keeps the pids `waitpid` reports still running; disarmed once none are. */
  private def reapPending(): Unit =
    pending = pending.filter(pid => waitpid(pid, null, WNOHANG) == 0)
    sessionEnd = sessionEnd.intersect(pending)

  private val onReapTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (_data: Ptr[Byte]) =>
      reapPending()
      if pending.nonEmpty then WaylandEventLoop.timerUpdate(reapTimer, ReapPollMs)
      0

  /**
   * Compositor shutdown: the bounded wait for session-end spawns
   * (10 ms `WNOHANG` polls, at most `SessionEndWaitMs`), then one last
   * `WNOHANG` pass, as `Scratch.shutdown`.
   */
  def shutdown(): Unit =
    reapPending()
    if sessionEnd.nonEmpty then
      val start = System.nanoTime()
      def elapsedMs = ((System.nanoTime() - start) / 1000000L).toInt
      while sessionEnd.nonEmpty && elapsedMs < SessionEndWaitMs do
        Thread.sleep(ReapPollMs.toLong)
        reapPending()
      if sessionEnd.isEmpty then
        stdio.fprintf(stdio.stderr, c"[compositor] session-end process done after %d ms\n", elapsedMs)
      else
        stdio.fprintf(stdio.stderr, c"[compositor] session-end process still running after %d ms; exiting\n", elapsedMs)
    pending = Set.empty
    sessionEnd = Set.empty
