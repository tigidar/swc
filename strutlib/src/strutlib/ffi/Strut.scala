package strutlib.ffi

import scala.scalanative.unsafe.*

/**
 * FFI to `strut_helpers.c` — the Wayland layer-shell client shim.
 *
 * Same convention as the compositor's `ffi.Helpers`: every wayland-client
 * struct access and listener registration is encapsulated in C, so nothing
 * here needs to know a struct layout.
 */
@extern
object Strut:

  /** Connect, bind globals. 0 = ok; -5 = compositor has no layer-shell. */
  def strut_connect(): CInt = extern

  def strut_has_layer_shell(): CInt = extern

  /** Enable `[strut] pointer ...` logging of enter/leave/motion/button. */
  def strut_set_log_pointer(on: CInt): Unit = extern

  /** Create the layer surface from pure geometry; `kbd` is the keyboard interactivity (0 none). 0 = ok. */
  def strut_create_panel(
    layer:  CUnsignedInt,
    anchor: CUnsignedInt,
    excl:   CInt,
    reqW:   CInt,
    reqH:   CInt,
    kbd:    CUnsignedInt,
    ns:     CString
  ): CInt = extern

  /**
   * Re-request size/exclusive zone on the already-created layer
   * surface and wait for the compositor's new configure — the round trip an
   * auto-hide state change needs before the buffer is reallocated and
   * repainted. 0 = ok; -1 = no panel surface yet; -2 = no configure arrived.
   */
  def strut_resize_panel(reqW: CInt, reqH: CInt, excl: CInt): CInt = extern

  def strut_configured_width():  CInt = extern
  def strut_configured_height(): CInt = extern
  def strut_closed():            CInt = extern

  /** Allocate the ARGB8888 shm buffer. 0 = ok. */
  def strut_alloc_buffer(w: CInt, h: CInt): CInt = extern

  /** Mapped pixel data, stride = width * 4: `core.widget.RasterNative`'s sink. */
  def strut_pixels(): Ptr[CUnsignedChar] = extern

  def strut_buffer_width():  CInt = extern
  def strut_buffer_height(): CInt = extern

  /** Local time into `out[0..6]` in `core.panel.ClockState` field order. 0 = ok, -1 = failure. */
  def strut_local_time(out: Ptr[CInt]): CInt = extern

  /** Attach, damage, commit, flush. */
  def strut_present(): Unit = extern

  // ── Pointer events, partial repaint, the detail popup ──

  /** Oldest queued pointer event into `out[0..5]` (kind, surface, x, y, button, pressed); 1 = there was one. */
  def strut_pointer_next(out: Ptr[CInt]): CInt = extern

  /** Queue a synthetic pointer event exactly as the `wl_pointer` listeners do (`--click`). */
  def strut_pointer_inject(kind: CInt, surface: CInt, x: CInt, y: CInt, button: CInt, pressed: CInt): Unit = extern

  /** Commit the panel buffer with only `(x, y, w, h)` damaged. */
  def strut_present_damage(x: CInt, y: CInt, w: CInt, h: CInt): Unit = extern

  /**
   * Popup `id` (1 the detail popup, 2 the config popup): an
   * overlay layer surface `w`x`h` at `core.panel.PopupPlacement`, buffer
   * allocated; `keyboardOnDemand` 1 asks for `on_demand` keyboard focus
   * (v4 layer shell). 0 = ok.
   */
  def strut_popup_open(
    id: CInt, anchor: CUnsignedInt, top: CInt, right: CInt, bottom: CInt, left: CInt, w: CInt, h: CInt,
    keyboardOnDemand: CInt, ns: CString
  ): CInt = extern

  def strut_popup_close(id: CInt): Unit = extern
  def strut_popup_is_open(id: CInt): CInt = extern
  def strut_popup_present(id: CInt): Unit = extern

  /** Popup `id`'s shm pixels (null when closed) and size — `RasterNative`'s sink, like `strut_pixels`. */
  def strut_popup_pixels(id: CInt): Ptr[CUnsignedChar] = extern
  def strut_popup_width(id: CInt):  CInt = extern
  def strut_popup_height(id: CInt): CInt = extern

  // ── Keyboard events, panel replacement ──

  /** The bound `zwlr_layer_shell_v1` version: `min(4, advertised)`. */
  def strut_layer_shell_version(): CInt = extern

  /**
   * Oldest queued key event into `out[0..6]` (kind 0 key / 1 enter / 2 leave, surface, evdev code, pressed,
   * mods, keysym, UTF-32); 1 = there was one. Keysym and UTF-32 come from the compositor's keymap
   * through xkbcommon (0 before a keymap arrived and for [[strut_key_inject]]); held keys repeat from
   * `repeat_info` as further presses.
   */
  def strut_key_next(out: Ptr[CInt]): CInt = extern

  /** Queue a synthetic key event as the `wl_keyboard` listeners do, without a keysym (`--key`, `--type`). */
  def strut_key_inject(kind: CInt, surface: CInt, code: CInt, pressed: CInt, mods: CInt): Unit = extern

  /** Destroy and re-create the panel's layer surface at a new placement; waits for the configure. 0 = ok. */
  def strut_replace_panel(
    layer: CUnsignedInt, anchor: CUnsignedInt, excl: CInt, reqW: CInt, reqH: CInt, ns: CString
  ): CInt = extern

  /** poll(2) one fd for input: > 0 readable (or hung up), 0 timed out, < 0 error. */
  def strut_wait_readable(fd: CInt, timeoutMs: CInt): CInt = extern

  /** Periodic CLOCK_MONOTONIC timerfd (TFD_NONBLOCK). Returns the fd, or -1. */
  def strut_timer_create(intervalMs: CInt): CInt = extern

  /** Expiration count since the last read; 0 on EAGAIN. */
  def strut_timer_read(fd: CInt): CLongLong = extern

  /** SIGUSR1/SIGUSR2 self-pipe. Idempotent; returns the read end, or -1. */
  def strut_install_signal_pipe(): CInt = extern

  /** Drains the pipe, counting each signal separately. */
  def strut_drain_signal_pipe(fd: CInt, usr1: Ptr[CInt], usr2: Ptr[CInt]): CInt = extern

  /**
   * The auto-hide grace timer — a one-shot `CLOCK_MONOTONIC`
   * `timerfd`, created disarmed (never `TFD_NONBLOCK` periodic like
   * [[strut_timer_create]]'s tick: it must fire exactly once per arm, not
   * repeat). Returns the fd, or -1.
   */
  def strut_grace_timer_create(): CInt = extern

  /** Arm the grace timer for `ms` milliseconds, one-shot. */
  def strut_grace_timer_arm(fd: CInt, ms: CInt): Unit = extern

  /** Disarm the grace timer, cancelling any pending expiration without closing the fd. */
  def strut_grace_timer_disarm(fd: CInt): Unit = extern

  /**
   * poll(2) over the display fd plus `timerFd`/`signalFd`/`ipcFd`/`graceFd`.
   * Bit 0 = timer readable, bit 1 = signal pipe readable, bit 2 = IPC socket
   * readable or hung up (`ipcFd` < 0 is ignored), bit 3 = the
   * auto-hide grace timer readable (`graceFd` < 0 is ignored);
   * 0 on EINTR; -1 on a dead display.
   */
  def strut_poll(timerFd: CInt, signalFd: CInt, ipcFd: CInt, graceFd: CInt, timeoutMs: CInt): CInt = extern

  /** SIGTERM through the self-pipe — the drain sets [[strut_closed]]. After [[strut_install_signal_pipe]]; 0 = ok. */
  def strut_catch_sigterm(): CInt = extern

  /** SIGHUP through the self-pipe — counted for [[strut_take_hangups]]. After [[strut_install_signal_pipe]]; 0 = ok. */
  def strut_catch_sighup(): CInt = extern

  /** The SIGHUPs the drain counted since the last call; clears the count. */
  def strut_take_hangups(): CInt = extern

  // ── The xdg-shell toplevel (`strutlib.Surface.Toplevel`) ──

  def helper_has_xdg_wm_base(): CInt = extern

  /** wl_surface + xdg_surface + xdg_toplevel, no commit; `minW`/`minH` > 0 → set_min_size. 0 ok, -1 no xdg_wm_base, -2 exists, -3 failed. */
  def helper_toplevel_create(minW: CInt, minH: CInt): CInt = extern

  /** Before the first commit: swc matches window rules at map time. */
  def helper_toplevel_set_app_id(id: CString): Unit = extern
  def helper_toplevel_set_title(title: CString): Unit = extern

  /** The bufferless initial commit, one round trip; 0 = the first configure arrived. */
  def helper_toplevel_commit_initial(): CInt = extern

  /** Bit 0 a configure awaits its ack, bit 1 the output scale changed, bit 2 a buffer was released (cleared on read). */
  def helper_toplevel_pending(): CInt = extern

  /** ack_configure the pending serial, adopt its size: 1 size changed, 0 same, -1 none pending. */
  def helper_toplevel_ack(): CInt = extern

  /** The acked logical size (0 = the client picks), integer scale, `activated` state. */
  def helper_toplevel_width(): CInt = extern
  def helper_toplevel_height(): CInt = extern
  def helper_toplevel_scale(): CInt = extern
  def helper_toplevel_activated(): CInt = extern

  /** Both `wl_shm` buffers at logical `w`x`h` × the scale, set_buffer_scale. 0 = ok. */
  def helper_toplevel_alloc(w: CInt, h: CInt): CInt = extern

  /** A released buffer to paint into; null = both held by the compositor (skip the frame). */
  def helper_toplevel_acquire(): Ptr[CUnsignedChar] = extern

  /** The acquired buffer's pixels (null when none), device size — `RasterNative`'s sink. */
  def helper_toplevel_pixels(): Ptr[CUnsignedChar] = extern
  def helper_toplevel_buffer_width(): CInt = extern
  def helper_toplevel_buffer_height(): CInt = extern

  /** Attach the acquired buffer, full damage, commit; busy until `wl_buffer.release`. */
  def helper_toplevel_present(): Unit = extern

  /** The acquired buffer's index in the pair, -1 when none is. */
  def helper_toplevel_acquired(): CInt = extern

  /** Damage one rect of the acquired buffer (buffer pixels); any number, then [[helper_toplevel_commit]]. */
  def helper_toplevel_present_damage(x: CInt, y: CInt, w: CInt, h: CInt): Unit = extern

  /** Attach the acquired buffer, commit with the damage added so far; busy until `wl_buffer.release`. */
  def helper_toplevel_commit(): Unit = extern

  def helper_toplevel_destroy(): Unit = extern

  def strut_finish(): Unit = extern
