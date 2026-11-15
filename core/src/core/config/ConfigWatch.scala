package core.config

/**
 * The pure half of `swcmsg watch-config` (design
 * runtime-config-control-plane §Options Explored B2). The watcher puts an
 * inotify watch on the overrides file's **parent directory** — the file may
 * not exist yet, and writers replace it by rename — and sends one
 * `reload-config` per burst of relevant events.
 */
object ConfigWatch:

  // inotify(7) event bits (<sys/inotify.h>, stable kernel ABI).
  final val InCloseWrite = 0x00000008
  final val InMovedTo    = 0x00000080
  final val InDelete     = 0x00000200
  final val InDeleteSelf = 0x00000400
  final val InMoveSelf   = 0x00000800
  final val InIgnored    = 0x00008000

  /** The mask the watcher registers on the parent directory. */
  final val WatchMask = InCloseWrite | InMovedTo | InDelete | InDeleteSelf | InMoveSelf

  /** The default coalescing window: a `tmp` + `mv` writer's close and rename land inside it. */
  final val DefaultWindowMs = 250L

  /** `path`'s last component (`path` itself when it has no `/`). */
  def basename(path: String): String =
    val trimmed = path.reverse.dropWhile(_ == '/').reverse
    val i = trimmed.lastIndexOf('/')
    if i < 0 then trimmed else trimmed.substring(i + 1)

  /** `path`'s directory: `.` for a bare name, `/` for a file in the root. */
  def parent(path: String): String =
    val trimmed = path.reverse.dropWhile(_ == '/').reverse
    val i = trimmed.lastIndexOf('/')
    if i < 0 then "." else if i == 0 then "/" else trimmed.substring(0, i)

  /**
   * True only when a directory event names the target's basename and is a
   * completed write (`IN_CLOSE_WRITE`), a rename onto it (`IN_MOVED_TO`) or
   * its removal (`IN_DELETE`). An open, a modify mid-write, or any other
   * file in the directory is not.
   */
  def relevant(eventName: String, mask: Int, target: String): Boolean =
    eventName == basename(target) && (mask & (InCloseWrite | InMovedTo | InDelete)) != 0

  /** True when the watch on the directory itself is gone (removed, renamed, unmounted). */
  def watchLost(mask: Int): Boolean =
    (mask & (InIgnored | InDeleteSelf | InMoveSelf)) != 0

/**
 * Trailing-edge coalescing: an event arms (or re-arms) the deadline
 * `windowMs` after it; the reload is due once that deadline passes with no
 * further event. Events closer together than the window are one burst and
 * so one reload.
 */
final case class Debounce(windowMs: Long, lastEvent: Option[Long] = None):

  def onEvent(nowMs: Long): Debounce = copy(lastEvent = Some(nowMs))

  def due(nowMs: Long): Boolean = lastEvent.exists(t => nowMs - t >= windowMs)

  /** The state after the reload fired. */
  def fired: Debounce = copy(lastEvent = None)

  /** The poll timeout until the deadline: `-1` (block) with nothing pending. */
  def timeoutMs(nowMs: Long): Int =
    lastEvent.fold(-1)(t => math.max(0L, t + windowMs - nowMs).toInt)

object Debounce:

  /**
   * The reload times a watcher produces for these event timestamps (ascending
   * ms): one per maximal run whose consecutive gaps are below `windowMs`, at
   * the run's last event + `windowMs`.
   */
  def reloads(events: Seq[Long], windowMs: Long): Seq[Long] =
    val (fires, last) = events.foldLeft((Vector.empty[Long], Debounce(windowMs))) { case ((acc, d), t) =>
      if d.due(t) then (acc :+ (d.lastEvent.get + windowMs), d.fired.onEvent(t))
      else (acc, d.onEvent(t))
    }
    last.lastEvent.fold(fires)(t => fires :+ (t + windowMs))
