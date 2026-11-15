package core.panel

import java.nio.charset.StandardCharsets

import swc.ipc.{OutputStatusInfo, StatusResponse}

/**
 * Compositor-supplied session state (panel-surface §2): the
 * workspaces and focused window of every output. It *is* swc's
 * `StatusResponse` — strut reads `swc.ipc` directly via `moduleDeps`, so
 * there is one definition of the wire shape, not a copy.
 */
type SessionStatus = StatusResponse

object SessionStatus:
  /** No compositor feed (yet): no outputs, so the workspace widget draws nothing. */
  val Empty: SessionStatus = StatusResponse(Nil)

/** A handle on one [[StatusSource.subscribe]] registration. */
trait Subscription:
  def cancel(): Unit

/**
 * The one compositor-coupled port of the panel (panel-surface §2). Optional:
 * with [[NoStatusSource]] the panel still shows clock, battery, temperature
 * and memory. `subscribe` calls `f` on every change of [[current]]; it does
 * not replay the current value.
 */
trait StatusSource:
  def current: SessionStatus
  def subscribe(f: SessionStatus => Unit): Subscription

/** The default when there is no compositor feed: always empty, never calls back. */
object NoStatusSource extends StatusSource:
  def current: SessionStatus = SessionStatus.Empty
  def subscribe(f: SessionStatus => Unit): Subscription = () => ()

/**
 * Which output's status the panel shows (panel-surface §4's `OutputSelector`).
 * Choice: one panel, placed by the compositor on the focused output
 * (no `wl_output` passed to `get_layer_surface`), showing the focused output's
 * workspaces — so the indicator follows focus across outputs. `Named` pins it
 * to one output; it falls back to `Focused` while that output is absent.
 */
enum OutputSelector:
  case Focused
  case Named(name: String)

object OutputSelector:

  /** The output to display: `Focused` → the focused one, else the first; `None` with no outputs. */
  def select(status: SessionStatus, selector: OutputSelector): Option[OutputStatusInfo] =
    def focused = status.outputs.find(_.focused).orElse(status.outputs.headOption)
    selector match
      case Focused     => focused
      case Named(name) => status.outputs.find(_.name == name).orElse(focused)

/**
 * Newline-delimited frames of a `subscribe` connection, split at
 * byte level — `\n` never occurs inside a UTF-8 multi-byte sequence, so a
 * chunk boundary that cuts a character in half is harmless — and classified
 * with [[StatusFrames.classify]]. Pure: the shell feeds whatever
 * `read(2)` gave.
 */
final case class StatusFeed(pending: Vector[Byte] = Vector.empty):

  /**
   * Append `chunk`; every complete line becomes one [[StatusFrame]]. A partial
   * line longer than [[StatusFeed.MaxLine]] is dropped as one `Fatal`.
   */
  def feed(chunk: Array[Byte]): (StatusFeed, Vector[StatusFrame]) =
    val out = Vector.newBuilder[StatusFrame]
    var buf = pending
    chunk.foreach { b =>
      if b == '\n'.toByte then
        val line = new String(buf.toArray, StandardCharsets.UTF_8).trim
        if line.nonEmpty then out += StatusFrames.classify(line)
        buf = Vector.empty
      else buf = buf :+ b
    }
    if buf.length > StatusFeed.MaxLine then
      out += StatusFrame.Fatal(s"frame longer than ${StatusFeed.MaxLine} bytes dropped")
      buf = Vector.empty
    (StatusFeed(buf), out.result())

object StatusFeed:

  /** Far above any real frame (9 workspaces × a few outputs + titles); bounds a runaway peer. */
  val MaxLine: Int = 65536
