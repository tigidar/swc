package core.plugin

/**
 * The per-plugin tick schedule driving strut's single `poll(2)` loop
 * (design [[projects.internal.strut.designs.wasm-plugin-host]] §3, amended
 * 2026-10-20): no `timerfd` per plugin — [[timeoutMs]] feeds
 * `strut_poll`'s existing `timeout_ms` instead, so N plugins cost zero fds.
 * `next` holds each scheduled plugin's absolute next-due time in ms; a
 * plugin absent from the map is not scheduled. Re-registering a plugin after
 * its tick fires (with whatever interval the caller currently has for it,
 * read from the guest's `poll-interval-ms` export) is [[register]], not part
 * of [[due]] — the schedule itself does not remember intervals.
 */
final case class TickSchedule(next: Map[String, Long]):

  /** Due plugin names (each at most once) and the schedule with them removed. */
  def due(nowMs: Long): (List[String], TickSchedule) =
    val (dueEntries, remaining) = next.partition { case (_, t) => t <= nowMs }
    (dueEntries.keys.toList, TickSchedule(remaining))

  /** `-1` when no plugin ticks, else ms to the earliest deadline, `>= 0`. */
  def timeoutMs(nowMs: Long): Int =
    if next.isEmpty then -1
    else math.min(Int.MaxValue.toLong, math.max(0L, next.values.min - nowMs)).toInt

object TickSchedule:

  val Empty: TickSchedule = TickSchedule(Map.empty)

  val MinIntervalMs = 100L

  /**
   * Registers (or re-registers) one plugin's next deadline, `intervalMs`
   * from now. `0` disables the plugin (removed from the schedule, never
   * ticked again until re-registered with a non-zero interval); below
   * [[MinIntervalMs]] is raised to it, with one warning — late or coalesced
   * ticks, once a plugin falls behind, still produce a single `due` entry
   * per call, never a burst.
   */
  def register(sched: TickSchedule, name: String, intervalMs: Long, nowMs: Long): (TickSchedule, List[String]) =
    if intervalMs == 0 then (TickSchedule(sched.next - name), Nil)
    else if intervalMs < MinIntervalMs then
      (TickSchedule(sched.next.updated(name, nowMs + MinIntervalMs)), List(s"$name: poll-interval-ms $intervalMs raised to $MinIntervalMs"))
    else
      (TickSchedule(sched.next.updated(name, nowMs + intervalMs)), Nil)
