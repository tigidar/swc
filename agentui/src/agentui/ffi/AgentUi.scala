package agentui.ffi

import scala.scalanative.unsafe.*

/**
 * FFI to `agentui_helpers.c` — the window's own clipboard paste and copy.
 * The seat and the `wl_data_device_manager` global are strutlib's
 * (`ffi.Strut`); this is the thin agentui-only layer on top of them.
 */
@extern
object AgentUi:

  /** The data device off strutlib's manager and seat, after `strut_connect()`. 0 = ok. */
  def agentui_data_device_init(): CInt = extern

  /** 1 = the current selection offers `text/plain;charset=utf-8`. */
  def agentui_paste_available(): CInt = extern

  /** `receive` into `buf[0..cap)`, stopping at `cap`: the bytes read (0..cap), or -1 with no text offer. */
  def agentui_paste_read(buf: Ptr[Byte], cap: CInt): CInt = extern

  /** Offer `bytes[0..len)` as the selection, with the last key press's serial. 0 = set. */
  def agentui_copy_set(bytes: Ptr[Byte], len: CInt): CInt = extern

  /** One round of non-blocking writes to the readers; the transfers still open. */
  def agentui_copy_pump(): CInt = extern

  /** The lock wipe — withdraw the selection, destroy the source, close the transfers, zero the bytes. 1 = there was a copy. */
  def agentui_copy_clear(): CInt = extern
