package compositor

import scala.scalanative.unsafe.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.*

import core.state.{EventHandler, IdleHandler}
import core.output.ScreenCycleConfig
import kyo.Frame

private[compositor] object IdleTimers:
  import Server.*
  import Log.*
  import Effects.executeEffect

  /**
   * Saturating `Long` ms → `Int` for `wl_event_source_timer_update`, which
   * takes a plain C `int`: an unclamped narrowing wraps negative above
   * `Int.MaxValue` ms, disarming the timer instead of delaying it.
   * `floor` lets [[screenCycle]] keep its "never disarm" minimum of `1` while
   * every other caller floors at `0` (a 0 ms update disarms a wl timer).
   */
  private def saturatingMs(ms: Long, floor: Long = 0L): Int =
    Math.min(Int.MaxValue.toLong, Math.max(floor, ms)).toInt

  /** Printed by [[setIdleTimeout]] / [[setScreenOffTimeout]] so a VM check can grep it. */
  private def timeoutLogLine(kind: String, ms: Long): String =
    if ms <= 0 then s"[compositor] $kind timeout off"
    else s"[compositor] $kind timeout ${ms / 1000} s"

  /**
   * Arm the idle auto-lock timer. The timer is one-shot and re-arms itself for
   * the remaining time until the deadline each time it fires, so it only wakes
   * the CPU near the deadline (no periodic polling). When the deadline passes
   * with no input, `IdleHandler.checkIdle` emits `TerminateDisplay` and the
   * compositor exits — returning the session to the TTY login prompt.
   */
  def initIdleTimer(loop: Ptr[WlEventLoop]): Unit =
    if config.idleTimeoutMs <= 0 then return
    // Seed last-activity to "now" so an idle user who never touches the input
    // still locks one timeout period after startup.
    wm = wm.copy(lastActivityMs = WaylandEventLoop.nowMsec().toLong)
    idleTimer = WaylandEventLoop.addTimer(loop, onIdleTimer, null)
    WaylandEventLoop.timerUpdate(idleTimer, saturatingMs(config.idleTimeoutMs))

  private val onIdleTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (_data: Ptr[Byte]) =>
      val now = WaylandEventLoop.nowMsec().toLong
      val (ns, effs, _) = EventHandler.run(config, wm)(IdleHandler.checkIdle(now))
      commitState(ns)
      effs.foreach(executeEffect)
      // Re-arm for the time still remaining until the deadline. If checkIdle
      // emitted TerminateDisplay this is moot (the loop is exiting); otherwise
      // arm exactly until the next possible deadline so we don't busy-wait.
      val remaining = config.idleTimeoutMs - IdleHandler.idleElapsed(wm.lastActivityMs, now)
      val armMs = if remaining < 1 then config.idleTimeoutMs else remaining
      WaylandEventLoop.timerUpdate(idleTimer, saturatingMs(armMs))
      0

  /**
   * Change the idle auto-lock timeout at runtime (from an IPC command).
   *
   * Updates the shell's [[Server.config]] and re-arms the wl idle timer. The
   * timer is created lazily if idle auto-lock was disabled at startup, and
   * disarmed (delay 0) when `ms <= 0`. The last-activity baseline is reset to
   * "now" so the new timeout is measured from the moment of the change rather
   * than firing immediately against a stale deadline.
   */
  def setIdleTimeout(ms: Long): Unit =
    config = config.copy(idleTimeoutMs = ms)
    logLine(timeoutLogLine("idle", ms))
    if ms <= 0 then
      if idleTimer != null then WaylandEventLoop.timerUpdate(idleTimer, 0)
    else
      wm = wm.copy(lastActivityMs = WaylandEventLoop.nowMsec().toLong)
      if idleTimer == null then
        val loop = wl_display_get_event_loop(display)
        idleTimer = WaylandEventLoop.addTimer(loop, onIdleTimer, null)
      WaylandEventLoop.timerUpdate(idleTimer, saturatingMs(ms))

  /**
   * Arm the screen-off (DPMS) timer. Same self-rearming, near-deadline-wake
   * shape as the idle timer, but on fire it powers the outputs off via
   * `IdleHandler.checkScreenOff` → `SetScreenOff(true)` — it never locks,
   * suspends, or exits. The next real input re-enables the outputs and pushes
   * the deadline out. Independent of the auto-lock timer, so it runs in all
   * modes (default ~7 minutes; disabled when the timeout is 0).
   */
  def initScreenOffTimer(loop: Ptr[WlEventLoop]): Unit =
    if config.screenOffTimeoutMs <= 0 then return
    // Seed last-activity if the idle timer didn't already (it may be disabled).
    if wm.lastActivityMs <= 0 then
      wm = wm.copy(lastActivityMs = WaylandEventLoop.nowMsec().toLong)
    dpmsTimer = WaylandEventLoop.addTimer(loop, onDpmsTimer, null)
    WaylandEventLoop.timerUpdate(dpmsTimer, saturatingMs(config.screenOffTimeoutMs))

  private val onDpmsTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (_data: Ptr[Byte]) =>
      val now = WaylandEventLoop.nowMsec().toLong
      val (ns, effs, _) = EventHandler.run(config, wm)(IdleHandler.checkScreenOff(now))
      commitState(ns)
      effs.foreach(executeEffect)
      // Re-arm for the time still remaining until the deadline (full timeout if
      // the deadline has already passed — the screen-off flag makes a repeat
      // fire a no-op until the next input).
      val remaining = config.screenOffTimeoutMs - IdleHandler.idleElapsed(wm.lastActivityMs, now)
      val armMs = if remaining < 1 then config.screenOffTimeoutMs else remaining
      WaylandEventLoop.timerUpdate(dpmsTimer, saturatingMs(armMs))
      0

  /**
   * Change the screen-off (DPMS) timeout at runtime (from an IPC command).
   * Mirrors [[setIdleTimeout]]: updates `config`, resets the last-activity
   * baseline, and lazily creates / disarms the wl timer.
   */
  def setScreenOffTimeout(ms: Long): Unit =
    config = config.copy(screenOffTimeoutMs = ms)
    logLine(timeoutLogLine("screen-off", ms))
    if ms <= 0 then
      if dpmsTimer != null then WaylandEventLoop.timerUpdate(dpmsTimer, 0)
    else
      wm = wm.copy(lastActivityMs = WaylandEventLoop.nowMsec().toLong)
      if dpmsTimer == null then
        val loop = wl_display_get_event_loop(display)
        dpmsTimer = WaylandEventLoop.addTimer(loop, onDpmsTimer, null)
      WaylandEventLoop.timerUpdate(dpmsTimer, saturatingMs(ms))

  /**
   * Every output off now, on again `ms` later from a wl timer, so
   * clients are served while the screens are dark. A cycle while one is
   * pending turns the outputs off again and restarts the timer. `screenOff`
   * and the idle timers are left as they were.
   */
  def screenCycle(ms: Long): Unit =
    logLine(ScreenCycleConfig.logLine(outputPtrMap.size, ms))
    Outputs.setOutputsEnabled(false)
    if screenCycleTimer == null then
      screenCycleTimer = WaylandEventLoop.addTimer(wl_display_get_event_loop(display), onScreenCycleTimer, null)
    // A 0 ms update disarms a wl timer: a 0 s cycle turns on after 1 ms.
    WaylandEventLoop.timerUpdate(screenCycleTimer, saturatingMs(ms, floor = 1L))

  private val onScreenCycleTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (_data: Ptr[Byte]) =>
      // The screen-off idle timer fired during the cycle: stay off until input.
      if wm.screenOff then logLine("[compositor] screen cycle: outputs stay off (screen-off idle)")
      else
        logLine(s"[compositor] screen cycle: on ${outputPtrMap.size} outputs")
        Outputs.setOutputsEnabled(true)
      0
