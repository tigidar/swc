package compositor.ffi

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** Opaque handle for a Wayland event source. */
type WlEventSource = CStruct0

/**
 * C helpers for wayland event loop fd registration.
 *
 * These go through wlr_helpers.c because wl_event_loop_add_fd takes a
 * C function pointer (wl_event_loop_fd_func_t) and Scala Native's
 * CFuncPtr ABI doesn't always match what the C side expects when passed
 * directly via @extern @link.
 */
@extern
object WaylandEventLoop:
  @name("helper_event_loop_add_fd")
  def addFd(
    loop:     Ptr[WlEventLoop],
    fd:       CInt,
    callback: CFuncPtr3[CInt, CUnsignedInt, Ptr[Byte], CInt],
    data:     Ptr[Byte]
  ): Ptr[WlEventSource] = extern

  @name("wl_event_source_remove")
  def removeSource(source: Ptr[WlEventSource]): CInt = extern

  /** Set the events an fd source polls; a mask of 0 stops the polling. */
  @name("wl_event_source_fd_update")
  def fdUpdate(source: Ptr[WlEventSource], mask: CUnsignedInt): CInt = extern

  /** Register a timer source; arm/re-arm it via [[timerUpdate]]. The callback
    * is `int (*)(void *data)`. */
  @name("helper_event_loop_add_timer")
  def addTimer(
    loop:     Ptr[WlEventLoop],
    callback: CFuncPtr1[Ptr[Byte], CInt],
    data:     Ptr[Byte]
  ): Ptr[WlEventSource] = extern

  /** Run `callback` once, on the next loop iteration with nothing else to
    * do; the source removes itself after dispatch. `void (*)(void *data)`. */
  @name("wl_event_loop_add_idle")
  def addIdle(
    loop:     Ptr[WlEventLoop],
    callback: CFuncPtr1[Ptr[Byte], Unit],
    data:     Ptr[Byte]
  ): Ptr[WlEventSource] = extern

  /** Arm the timer to fire after `ms` milliseconds (0 disarms). */
  @name("wl_event_source_timer_update")
  def timerUpdate(source: Ptr[WlEventSource], ms: CInt): CInt = extern

  /** Install process-wide SIGTERM/SIGINT/SIGHUP handlers and return the read
    * end of their self-pipe, for registration with [[addFd]].
    * Returns -1 on failure. Idempotent.
    *
    * Deliberately not `wl_event_loop_add_signal`: that blocks the signal with
    * thread-scoped `sigprocmask`, which cannot catch a process-directed signal
    * under Scala Native's multithreaded runtime — the signal lands on another
    * thread and kills the process (measured: exit 143, no teardown). */
  @name("helper_install_signal_pipe")
  def installSignalPipe(): CInt = extern

  /** Drain the self-pipe; returns the last signal number seen (0 if none). */
  @name("helper_drain_signal_pipe")
  def drainSignalPipe(fd: CInt): CInt = extern

  /** Current CLOCK_MONOTONIC milliseconds, truncated to 32 bits. */
  @name("helper_now_msec")
  def nowMsec(): CUnsignedInt = extern
