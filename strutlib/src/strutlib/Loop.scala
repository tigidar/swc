package strutlib

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio

import core.panel.PointerEvent
import strutlib.ffi.Strut.*
import strutlib.Input.{KeyEvent, drainKeys, drainPointer}

/** The client's `poll(2)` loop, moved out of `strut.Main`. */
object Loop:

  /** Events delivered by the poll loop. */
  enum LoopEvent:
    case Tick(expirations: Long)
    case ToggleRequested
    case ReloadRequested
    case GraceElapsed

  /**
   * poll(2) over the display fd, the 1 Hz timerfd, the SIGUSR1/SIGUSR2
   * self-pipe, the auto-hide grace timerfd and swc's status
   * subscription when connected. Ends on `-1` from `strut_poll`
   * or `strut_closed() != 0`. The status source is the caller's
   * (`statusFd` -1 = none, `onStatus` on readable) and the tick is `tickMs`.
   *
   * The loop is the same for either [[Surface]] kind — it only
   * dispatches the display. `onDispatched` runs once per iteration after the
   * drains: a `Surface.Toplevel` client calls `Surface.Toplevel.sync` there
   * (ack, buffer realloc, repaint); a `Toplevel`'s `close` sets
   * `strut_closed()` and ends the loop like the layer surface's `closed`.
   */
  def runLoop(
    timerFd: CInt,
    signalFd: CInt,
    graceFd: CInt,
    statusFd: () => CInt,
    onStatus: () => Unit,
    tickMs: Int,
    logLoop: Boolean,
    onTick: () => Unit,
    onReload: () => Unit,
    onToggle: () => Unit,
    onGrace: () => Unit,
    onPointer: PointerEvent => Unit,
    onKey: KeyEvent => Unit,
    pluginTimeoutMs: () => Int,
    onPlugins: () => Unit,
    onDispatched: () => Unit = () => ()
  ): Unit =
    def onEvent(ev: LoopEvent): Unit = ev match
      case LoopEvent.Tick(n) =>
        if logLoop then stdio.fprintf(stdio.stderr, c"[strut] tick %d\n", n.toInt)
        onTick()
      case LoopEvent.ToggleRequested =>
        stdio.fprintf(stdio.stderr, c"[strut] signal: toggle\n")
        onToggle()
      case LoopEvent.ReloadRequested =>
        stdio.fprintf(stdio.stderr, c"[strut] signal: reload\n")
        onReload()
      case LoopEvent.GraceElapsed =>
        onGrace()

    var running = true
    while running do
      // min(native tick, the plugins' next tick or retry).
      val pluginTimeout = pluginTimeoutMs()
      val timeout = if pluginTimeout < 0 then tickMs else math.min(tickMs, pluginTimeout)
      val mask = strut_poll(timerFd, signalFd, statusFd(), graceFd, timeout)
      if mask < 0 then
        running = false
      else
        if (mask & 1) != 0 then
          val expirations = strut_timer_read(timerFd)
          if expirations > 0L then onEvent(LoopEvent.Tick(expirations))

        if (mask & 2) != 0 then
          val usr1 = stackalloc[CInt]()
          val usr2 = stackalloc[CInt]()
          !usr1 = 0
          !usr2 = 0
          strut_drain_signal_pipe(signalFd, usr1, usr2)

          var i = 0
          while i < !usr1 do
            onEvent(LoopEvent.ToggleRequested)
            i += 1

          i = 0
          while i < !usr2 do
            onEvent(LoopEvent.ReloadRequested)
            i += 1

        if (mask & 4) != 0 then onStatus()

        if (mask & 8) != 0 then
          val graceExpirations = strut_timer_read(graceFd)
          if graceExpirations > 0L then onEvent(LoopEvent.GraceElapsed)

        // Dispatch ran inside strut_poll; synthetic clicks were queued by onTick.
        drainPointer(onPointer)
        drainKeys(onKey)
        onPlugins()
        onDispatched()

        if strut_closed() != 0 then running = false
