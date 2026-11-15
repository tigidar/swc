package agentui

import java.nio.charset.StandardCharsets

import scala.scalanative.posix.fcntl
import scala.scalanative.posix.sys.stat
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.stdio

import agentui.ffi.AgentUi.*
import core.agent.LinkEvent
import core.chat.{AgentConfig, ChatWindow, ChatWindowState, UiIntent, WindowInput, WindowPointer}
import core.config.{AgentUiConfig, AgentUiFont}
import core.geometry.{Rect, Size}
import core.ipc.{AgentRequest, ChatEvent}
import core.panel.PointerEvent
import core.widget.{BufferAge, CellFont, Draw, TextArea, WidgetInput}
import strutlib.{Config, Input}
import strutlib.Input.KeyEvent
import strutlib.Loop.runLoop
import strutlib.Surface
import strutlib.Surface.fail
import strutlib.ffi.Strut.*

/**
 * The agentica window (agentica-window design §1, §4) — a
 * `strutlib.Surface.Toplevel` with app id and title `agentica`, the
 * sidebar / transcript / input regions of `core.chat.ChatWindow` painted
 * through `strutlib.Paint` into the toplevel's two `wl_shm` buffers at the
 * entered output's integer scale. Keys arrive between
 * `wl_keyboard.enter`/`leave` through strutlib's xkbcommon keymap; each press
 * becomes a [[WindowInput]] (Shift+Return → `NewLine`) for
 * `ChatWindow.handle`. Its requests go to the harness over
 * [[SocketLink]] (one transport, the window starts no process) and are logged
 * (`[agentica-ui] request query <id> (<n> chars)` / `cancel <id>`), never their
 * text; the link is tried at start and on a 2 s timer while it is down, and its
 * events fold through `ChatWindow.event` once per loop iteration. Ctrl+V reads the clipboard's current
 * `text/plain;charset=utf-8` offer (`agentui_helpers.c`) straight into the
 * editor, logged as `[agentica-ui] paste <n> bytes, editor <m> bytes`.
 * Font, sidebar width, transcript length and wipe-on-lock come from
 * `strutlib.Config.loadAgentUi` (the `agentui` section of `overrides.json`
 * over `/etc/swc/agentui.json`'s defaults and allowlist), at start and on
 * SIGUSR2; a re-read with a rejected file keeps the running config.
 * `--font` overrides the configured font. Tab moves the focus ring,
 * a right press on a transcript line opens its menu; the bookmark and promote
 * intents reach the wire through `ChatWindow.dispatch`, gated by the `hello`
 * sent on link up. `--pid-file` writes the pid the compositor's
 * claim rule reads (`$XDG_RUNTIME_DIR/agentica/ui.pid`), before the toplevel
 * maps, and removes it on the way out of the loop. The sidebar's tree
 * takes the keys while Tab has it there and a left press on its rows; `--dump-text`
 * writes the grid's text runs to stderr on SIGUSR1, for a check that cannot read pixels.
 * SIGHUP is swc's lock cue: with `wipeOnLock` the state is wiped
 * (`ChatWindow.lock`, a `cancel` for a pending query), logged `[agentica-ui] lock: wiped`.
 * Ctrl+C with the transcript focused offers `ChatWindow.copyText` as the
 * clipboard selection (`agentui_helpers.c`), logged `[agentica-ui] copy <n> lines, <m> bytes`
 * and shown as `copied <n> lines`; readers are written non-blocking from [[iterate]].
 * The wipe also withdraws that selection and zeroes its bytes
 * (`agentui_copy_clear`), logged `[agentica-ui] copy: cleared` when there was one.
 *
 * Exit 0 on `xdg_toplevel.close` or SIGTERM, 1 when the display goes away
 * or the compositor refuses the window, 2 on a bad command line.
 */
object Main:

  val AppId = "agentica"
  val Title = "agentica"

  /** The poll loop's idle timeout: the display, the signal pipe, the link and its retry timer wake it. */
  private val IdleMs = 1000

  /** The keysyms of the `v`/`V` key (design §4 "Clipboard paste": `XKB_MOD_NAME_CTRL` + `v`). */
  private val XkbV = 0x76
  private val XkbShiftV = 0x56
  private val XkbTab = 0xff09
  /** What xkb yields for Tab with Shift held. */
  private val XkbIsoLeftTab = 0xfe20
  /** The `u` key, Ctrl+U's editor clear. */
  private val XkbU = 0x75
  /** The `c`/`C` key, Ctrl+C's copy. */
  private val XkbC = 0x63
  private val XkbShiftC = 0x43

  /**
   * The loop's timeout while a copy is still being written. Choice: a short
   * bounded write round per iteration (`agentui_copy_pump`, up to EAGAIN) rather than
   * one more fd in `strut_poll`'s set, which watches for input only.
   */
  private val CopyPollMs = 5

  /** Linux evdev's `BTN_LEFT` and `BTN_RIGHT`. */
  private val BtnLeft = 0x110
  private val BtnRight = 0x111

  /** Ctrl held, the `v` key — the keysym itself does not change with Ctrl (unlike Shift's level). */
  def isPasteChord(p: KeyEvent.Press): Boolean = p.ctrl && (p.sym == XkbV || p.sym == XkbShiftV)

  /** Ctrl held, the `c` key. */
  def isCopyChord(p: KeyEvent.Press): Boolean = p.ctrl && (p.sym == XkbC || p.sym == XkbShiftC)

  private case class Args(font: Option[AgentUiFont] = None, pidFile: Option[String] = None, dumpText: Boolean = false)

  /**
   * `--font 8x16 | 16x32` (design §4), over the config's `font`; `None` = the config's.
   * `--pid-file <path>`. `--dump-text`.
   */
  private def parseArgs(args: List[String], parsed: Args = Args()): Either[String, Args] = args match
    case Nil                          => Right(parsed)
    case "--font" :: "16x32" :: rest  => parseArgs(rest, parsed.copy(font = Some(AgentUiFont.Spleen16x32)))
    case "--font" :: "8x16" :: rest   => parseArgs(rest, parsed.copy(font = Some(AgentUiFont.Spleen8x16)))
    case "--pid-file" :: path :: rest => parseArgs(rest, parsed.copy(pidFile = Some(path)))
    case "--dump-text" :: rest        => parseArgs(rest, parsed.copy(dumpText = true))
    case other                        => Left(s"unknown arguments: ${other.mkString(" ")}")

  /**
   * The pid in `path`, mode 0600, through a temporary name and a rename:
   * the compositor's reader never sees a partial file. `O_EXCL` does not follow a
   * link planted at the temporary name. `false` on any failure, nothing left behind.
   */
  private def writePidFile(path: String): Boolean =
    val pid = unistd.getpid().toString
    val tmp = s"$path.$pid.tmp"
    Zone:
      val ctmp = toCString(tmp)
      unistd.unlink(ctmp)
      val fd = fcntl.open(ctmp, fcntl.O_WRONLY | fcntl.O_CREAT | fcntl.O_EXCL, (stat.S_IRUSR | stat.S_IWUSR).toUInt)
      if fd < 0 then false
      else
        val line = s"$pid\n"
        val written = unistd.write(fd, toCString(line), line.length.toCSize)
        val closed = unistd.close(fd)
        val done = written == line.length && closed == 0 && stdio.rename(ctmp, toCString(path)) == 0
        if !done then unistd.unlink(ctmp)
        done

  /** The face for a configured font; `12x24` draws as 16x32 until that face is available. */
  def cellFont(f: AgentUiFont): CellFont = f match
    case AgentUiFont.Spleen8x16                            => CellFont.Spleen8x16
    case AgentUiFont.Spleen16x32 | AgentUiFont.Spleen12x24 => CellFont.Spleen16x32

  /** The whole buffer: the window background first (the cell grid's remainder), then the grid. */
  def frame(s: ChatWindowState, font: CellFont, buf: Size, sidebarCols: Int = ChatWindow.SidebarCols): Vector[Draw] =
    Draw.Rect(0, 0, buf.w, buf.h, ChatWindow.TranscriptBackground) +:
      ChatWindow.draws(s, font, font.columns(buf.w), font.rows(buf.h), sidebarCols)

  /**
   * A press as window input: the keysym through `WidgetInput.fromKeySym`, Return with
   * xkb's Shift → `NewLine`, Up/Down with it → `Extend`, Tab → `FocusNext`.
   * Shift+Tab → `FocusPrev`: `ISO_Left_Tab`, or `Tab` with Shift from a keymap with one
   * level per key (wtype's).
   * Ctrl+U (the keysym does not change with Ctrl, as [[isPasteChord]] notes) → `ClearInput`.
   */
  def windowInput(p: KeyEvent.Press): Option[WindowInput] =
    if p.sym == XkbIsoLeftTab || (p.sym == XkbTab && p.shift) then Some(WindowInput.FocusPrev)
    else if p.sym == XkbTab then Some(WindowInput.FocusNext)
    else if p.ctrl && p.sym == XkbU then Some(WindowInput.ClearInput)
    else
      Input.widgetInput(p).map {
        case WidgetInput.Submit if p.shift => WindowInput.NewLine
        case WidgetInput.Up if p.shift     => WindowInput.Extend(down = false)
        case WidgetInput.Down if p.shift   => WindowInput.Extend(down = true)
        case in                            => WindowInput.Key(in)
      }

  def main(args: Array[String]): Unit =
    val parsed = parseArgs(args.toList) match
      case Right(a) => a
      case Left(err) =>
        Zone:
          stdio.fprintf(stdio.stderr, c"agentica-ui: %s\n", toCString(err))
        stdio.fprintf(stdio.stderr, c"usage: agentica-ui [--font 8x16|16x32] [--pid-file <path>] [--dump-text]\n")
        System.exit(2)
        Args()
    val cliFont = parsed.font

    def logLine(line: String): Unit =
      Zone:
        stdio.fprintf(stdio.stderr, c"[agentica-ui] %s\n", toCString(line))

    // Every warning names its file; `running` is None only before the first load.
    def loadSettings(running: Option[AgentUiConfig]): AgentUiConfig =
      val loaded = Config.loadAgentUi()
      loaded.warnings.foreach(w => logLine(s"config: $w"))
      val cfg = running match
        case Some(r) if loaded.rejected.nonEmpty =>
          logLine(s"config: ${loaded.rejected.mkString(", ")} rejected; keeping the running config")
          r
        case _ => loaded.config
      val effective = cliFont.fold(cfg)(f => cfg.copy(font = f))
      if effective.font == AgentUiFont.Spleen12x24 then
        logLine("config: font 12x24 is not available yet; drawing 16x32")
      logLine(s"config: ${AgentUiConfig.show(effective)}")
      effective

    var settings = loadSettings(None)
    var font = cellFont(settings.font)

    val signalFd = strut_install_signal_pipe()
    // SIGHUP is swc's lock cue (`ScratchHandler.lockCue`), never its default action.
    if signalFd < 0 || strut_catch_sigterm() != 0 || strut_catch_sighup() != 0 then
      fail(c"failed to install the signal pipe")
    val rc = strut_connect()
    // -5 is "no layer shell": a toplevel does not need one.
    if rc != 0 && rc != -5 then fail(c"cannot connect to a Wayland display (is WAYLAND_DISPLAY set?)")
    if helper_has_xdg_wm_base() == 0 then fail(c"compositor does not advertise xdg_wm_base")
    // The data device off strutlib's manager/seat, already bound by strut_connect()'s
    // roundtrips. No compositor advertises none of these in practice; a failure just means Ctrl+V
    // is a no-op (agentui_paste_available stays 0), not fatal to the window.
    agentui_data_device_init()

    // On disk before the toplevel exists: the compositor reads it in the map event.
    parsed.pidFile.foreach { path =>
      if !writePidFile(path) then fail(c"cannot write the pid file")
    }

    // No minimum size: swc tiles regardless, and a grid below ChatWindow's minimum clamps.
    val created = Zone:
      Surface.create(Surface.Toplevel(AppId, Title, Size(0, 0)), 0, c"agentica")
    if created != 0 then fail(c"compositor did not configure the toplevel")

    var state = ChatWindowState.empty
    var dirty = true
    // What the last present showed and at which layout, and each buffer's rects since its own
    // last present. A frame skipped with both buffers held keeps `shown`, so its change is still in the
    // next `ChatWindow.changed`. `resync`: a configure or a new buffer pair, every buffer in full.
    var shown = state
    var shownLayout = (Size(0, 0), font, settings.sidebarColumns)
    var age = BufferAge.fresh(Rect(0, 0, 0, 0))
    var resync = true
    // Copy transfers still being written; the loop wakes every CopyPollMs while > 0.
    var copying = 0

    // The configured transcript length over ChatWindow.MaxLines (the reader caps it there).
    def capped(s: ChatWindowState): ChatWindowState =
      ChatWindow.keepLast(s, settings.transcriptLines)

    // SIGUSR2 (strut's hot-apply signal): re-read both files, repaint.
    def reload(): Unit =
      settings = loadSettings(Some(settings))
      font = cellFont(settings.font)
      state = capped(state)
      dirty = true
      resync = true

    // Never the harness's own lines, those go through `ChatWindow.event` to the transcript.
    val link = new SocketLink(AgentConfig.defaultSocket(Config.getenv(c"XDG_RUNTIME_DIR")),
      line => Zone(stdio.fprintf(stdio.stderr, c"[agentui] %s\n", toCString(line))))
    val retryFd = strut_timer_create(SocketLink.RetryMs)
    if retryFd < 0 then fail(c"failed to create the link's retry timer")

    def tryConnect(): Unit =
      if link.connect() then
        val (next, requests) = ChatWindow.connected(state)
        state = next
        dirty = true
        requests.foreach(send)

    def send(r: AgentRequest): Unit =
      log(r)
      link.send(r)

    // What `handle` and `pointer` emit: requests go out, intents through the `hello` gate.
    def emit(out: Vector[ChatWindow.Output]): Unit =
      out.foreach {
        case r: AgentRequest => send(r)
        case i: UiIntent =>
          val (next, requests) = ChatWindow.dispatch(state, i)
          state = next
          dirty = true
          requests.foreach(send)
      }

    // At most SocketLink.MaxLinesPerPoll events, then one redraw for all of them.
    def pumpLink(): Unit =
      link.poll().foreach { e =>
        e match
          case LinkEvent.Hello(v, features) =>
            stdio.fprintf(stdio.stderr, c"[agentica-ui] harness hello v%d (%d features)\n", v, features.length)
          case LinkEvent.Event(ChatEvent.Connectors(_, items, _)) =>
            stdio.fprintf(stdio.stderr, c"[agentica-ui] connectors %d items\n", items.length)
          case LinkEvent.Event(ChatEvent.Sessions(_, items, _)) =>
            stdio.fprintf(stdio.stderr, c"[agentica-ui] sessions %d items\n", items.length)
          case _ => ()
        val (next, requests) = ChatWindow.event(state, e)
        (next.foreign -- state.foreign).foreach(id => Zone(
          stdio.fprintf(stdio.stderr, c"[agentica-ui] foreign session %s: events dropped\n", toCString(id))))
        state = capped(next)
        dirty = true
        requests.foreach(send)
      }

    // The session locked, the view shown or hidden; `wipeOnLock` decides.
    def onLock(): Unit =
      val (next, requests) = ChatWindow.lock(state, settings.wipeOnLock)
      logLine(ChatWindow.lockLine(settings.wipeOnLock))
      // The copied lines live outside the state, on the clipboard source; the wipe takes them too.
      if settings.wipeOnLock && agentui_copy_clear() != 0 then
        copying = 0
        logLine("copy: cleared")
      if next != state then dirty = true
      state = next
      requests.foreach(send)

    // Once per loop iteration: the link, ack/realloc, the activated cue, then one redraw of the regions that
    // changed, plus what the acquired buffer missed while the other one was shown.
    // A frame skipped because both buffers are held stays dirty and is retried on the next wake-up,
    // which the compositor's wl_buffer.release causes (strutlib).
    def iterate(): Unit =
      copying = agentui_copy_pump()
      if strut_take_hangups() > 0 then onLock()
      pumpLink()
      if Surface.Toplevel.sync(Size(0, 0)) then
        dirty = true
        resync = true
      val activated = helper_toplevel_activated() != 0
      if activated != state.activated then
        state = state.copy(activated = activated)
        dirty = true
      if dirty then
        val buf = Surface.Toplevel.bufferSize
        val full = Rect(0, 0, buf.w, buf.h)
        val layout = (buf, font, settings.sidebarColumns)
        if resync || layout != shownLayout then age = BufferAge.fresh(full)
        val acquired = Surface.Toplevel.acquire()
        if acquired >= 0 then
          val regions = ChatWindow.regions(font.columns(buf.w), font.rows(buf.h), settings.sidebarColumns)
          val changed = ChatWindow.changed(shown, state, regions)
            .map(c => Rect(c.x * font.w, c.y * font.h, c.w * font.w, c.h * font.h))
          val plan = age.plan(changed, acquired)
          // A change no region draws (the query's byte count) is no frame.
          if plan.raster.isEmpty || Surface.Toplevel.present(frame(state, font, buf, settings.sidebarColumns), font, plan.raster) then
            dirty = false
            resync = false
            age = plan.next
            shown = state
            shownLayout = layout
            if plan.raster.nonEmpty then
              stdio.fprintf(stdio.stderr, c"[agentica-ui] window %dx%d scale %d cells %dx%d px %d\n",
                buf.w, buf.h, helper_toplevel_scale(), font.columns(buf.w), font.rows(buf.h),
                plan.raster.iterator.map(r => r.w * r.h).sum)

    def log(r: AgentRequest): Unit = r match
      case AgentRequest.Query(id, text, _) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] request query %lld (%d chars)\n", id, text.length)
      case AgentRequest.Cancel(id, _) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] request cancel %lld\n", id)
      case AgentRequest.Hello(v, _) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] hello v%d sent\n", v)
      case AgentRequest.Bookmark(_, roots, _) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] request bookmark (%d roots)\n", roots.length)
      case AgentRequest.Promote(id, _, _, _) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] request promote %lld\n", id)
      case AgentRequest.Unmark(_, _) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] request unmark\n")
      case AgentRequest.Open(_, _, _, _) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] session open sent\n")
      case AgentRequest.Attach(_, _) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] session attach sent\n")
      case AgentRequest.Connectors(_) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] connectors sent\n")
      case AgentRequest.Connect(_, _, _) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] connect sent\n")
      case AgentRequest.Sessions(_) =>
        stdio.fprintf(stdio.stderr, c"[agentica-ui] sessions sent\n")

    // Ctrl+V reads the clipboard directly (never through windowInput's
    // generic character mapping, which would otherwise insert a literal 'v').
    def paste(): Unit =
      if agentui_paste_available() != 0 then
        val text = Zone:
          val buf = alloc[Byte](TextArea.MaxBytes)
          val n = agentui_paste_read(buf, TextArea.MaxBytes)
          if n <= 0 then ""
          else
            val bytes = new Array[Byte](n)
            var i = 0
            while i < n do
              bytes(i) = buf(i)
              i += 1
            new String(bytes, StandardCharsets.UTF_8)
        if text.nonEmpty then
          val (handled, requests) = ChatWindow.handle(state, WindowInput.Paste(text))
          val next = capped(handled)
          if next != state then dirty = true
          stdio.fprintf(stdio.stderr, c"[agentica-ui] paste %d bytes, editor %d bytes\n",
            text.getBytes(StandardCharsets.UTF_8).length,
            next.input.text.getBytes(StandardCharsets.UTF_8).length)
          state = next
          emit(requests)

    // The selected lines as the clipboard selection; the log and the status line name the count only.
    def copy(): Unit =
      val lines = ChatWindow.copyLines(state)
      if lines.nonEmpty then
        val bytes = lines.mkString("\n").getBytes(StandardCharsets.UTF_8)
        val rc = Zone:
          val buf = alloc[Byte](math.max(1, bytes.length))
          var i = 0
          while i < bytes.length do
            buf(i) = bytes(i)
            i += 1
          agentui_copy_set(buf, bytes.length)
        if rc == 0 then
          stdio.fprintf(stdio.stderr, c"[agentica-ui] copy %d lines, %d bytes\n", lines.length, bytes.length)
          state = state.copy(status = Some(ChatWindow.copiedLine(lines.length)))
          dirty = true
        else stdio.fprintf(stdio.stderr, c"[agentica-ui] copy failed (%d)\n", rc)

    // Only presses on the toplevel reach the editor (the shim queues keys between enter and leave).
    def onKey(ev: KeyEvent): Unit = ev match
      case p: KeyEvent.Press if isPasteChord(p) => paste()
      case p: KeyEvent.Press if isCopyChord(p)  => copy()
      case p: KeyEvent.Press =>
        Main.windowInput(p).foreach { in =>
          val buf = Surface.Toplevel.bufferSize
          val (handled, requests) =
            ChatWindow.handle(state, in, font.columns(buf.w), font.rows(buf.h), settings.sidebarColumns)
          val next = capped(handled)
          if next != state then dirty = true
          state = next
          emit(requests)
        }
      case _ => ()

    // The shim's coordinates are logical, the grid is in buffer pixels of the font.
    var pointerX = 0
    var pointerY = 0
    def onPointer(ev: PointerEvent): Unit =
      def toCells(in: (Int, Int) => WindowPointer): Unit =
        val buf = Surface.Toplevel.bufferSize
        val scale = helper_toplevel_scale()
        val (next, out) = ChatWindow.pointer(state, in(pointerX * scale / font.w, pointerY * scale / font.h),
          font.columns(buf.w), font.rows(buf.h), settings.sidebarColumns)
        if next != state then dirty = true
        state = next
        emit(out)
      ev match
        case PointerEvent.Enter(_, x, y) =>
          pointerX = x
          pointerY = y
        case PointerEvent.Motion(x, y) =>
          pointerX = x
          pointerY = y
          toCells(WindowPointer.Move(_, _))
        case PointerEvent.Button(BtnRight, true) => toCells(WindowPointer.RightPress(_, _))
        case PointerEvent.Button(BtnLeft, true)  => toCells(WindowPointer.LeftPress(_, _))
        case _ => ()

    // One line per text run: its column, then its text. Only under `--dump-text`: it holds the transcript.
    def dumpText(): Unit =
      if parsed.dumpText then
        val buf = Surface.Toplevel.bufferSize
        ChatWindow.draws(state, font, font.columns(buf.w), font.rows(buf.h), settings.sidebarColumns).foreach {
          case t: Draw.Text => Zone(stdio.fprintf(stdio.stderr, c"[agentica-ui] text %d %s\n", t.x / font.w, toCString(t.s)))
          case _ => ()
        }

    tryConnect()
    iterate()
    // The link's fd only wakes the loop: `iterate` reads it. A backlog already read asks for a zero timeout.
    runLoop(retryFd, signalFd, -1, () => link.pollFd, () => (), IdleMs, false, tryConnect, reload, dumpText, () => (),
      onPointer, onKey, () => if link.backlog then 0 else if copying > 0 then CopyPollMs else -1, () => (), iterate)
    val code = if strut_closed() != 0 then 0 else 1
    parsed.pidFile.foreach(path => Zone(unistd.unlink(toCString(path))))
    stdio.fprintf(stdio.stderr, c"[agentica-ui] closed, exit %d\n", code)
    strut_finish()
    System.exit(code)
