package core.ipc

/** The two limits on IPC clients: a cap on the clients of one socket
  * file, subscribers included, and a deadline for the first complete line. The
  * shell holds the per-socket `refusing` flag and the per-client accept times.
  */
object IpcClientLimits:

  val MaxClientsPerSocket = 64

  val LineDeadlineMs = 5000

  enum Arrival:
    case Admit
    /** `logStart`: this connection starts a refusal, so it gets the one line. */
    case Refuse(logStart: Boolean)

  def arrival(clients: Int, refusing: Boolean): Arrival =
    if clients < MaxClientsPerSocket then Arrival.Admit
    else Arrival.Refuse(logStart = !refusing)

  /** After a close: a refusal in progress ends once the socket is under the cap. */
  def refusalEnds(clients: Int, refusing: Boolean): Boolean =
    refusing && clients < MaxClientsPerSocket

  /** Times are a monotonic millisecond clock truncated to 32 bits; the `Int`
    * subtraction stays right across its wrap, as a client waits only seconds.
    */
  def remainingMs(acceptedAtMs: Int, nowMs: Int): Int =
    LineDeadlineMs - (nowMs - acceptedAtMs)

  def expired[K](awaiting: Map[K, Int], nowMs: Int): Set[K] =
    awaiting.collect { case (k, at) if remainingMs(at, nowMs) <= 0 => k }.toSet

  /** The delay for the one deadline timer; `None` when no client is waiting, so
    * no timer is armed. At least 1 ms, as `wl_event_source_timer_update` reads 0
    * as disarm.
    */
  def nextWakeMs[K](awaiting: Map[K, Int], nowMs: Int): Option[Int] =
    awaiting.values.map(remainingMs(_, nowMs)).minOption.map(_.max(1))
