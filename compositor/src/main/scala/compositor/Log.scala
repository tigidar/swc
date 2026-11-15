package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio
import scala.scalanative.libc.stdlib

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wlroots.*

private[compositor] object Log:

  def logLine(line: String): Unit =
    Zone:
      val _ = stdio.fprintf(stdio.stderr, c"%s\n", toCString(line))

  def fatal(msg: CString): Nothing =
    stdio.fprintf(stdio.stderr, c"[compositor] FATAL: %s\n", msg)
    // Several fatal() sites run AFTER the backend (and hence the
    // session) exists. Exiting without releasing the VT strands the console —
    // and with Restart=on-failure systemd then restarts us into it.
    if Server.session != null then wlr_session_destroy(Server.session)
    stdlib.exit(1)
    throw new RuntimeException
