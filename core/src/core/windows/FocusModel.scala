package core.windows

/**
 * Pure focus policy model.
 *
 * Tracks which window (if any) currently has keyboard focus, and the
 * workspace's focus history: most recently focused first, bounded
 * to [[FocusModel.HistoryLimit]], the focused window (when any) at its head.
 * All transitions return a new FocusModel — this type is immutable.
 */
case class FocusModel(focused: Option[WindowId], history: List[WindowId] = Nil):

  /**
   * Request focus for `id`.
   * Sets focused to Some(id) iff the window exists in `windows` and is shown
   * (mapped, not minimized),
   * and moves `id` to the head of the history.
   * Otherwise returns this unchanged.
   */
  def focus(id: WindowId, windows: WindowList): FocusModel =
    windows.get(id) match
      case Some(s) if s.shown => FocusModel(Some(id), FocusModel.push(id, history))
      case _                   => this

  /**
   * Relinquish focus for `id`; `id` leaves the history either way (it was
   * unmapped, closed or moved away).
   *
   * - If `focused != Some(id)`, focus is unchanged.
   * - Otherwise clears focus and selects the first window from
   *   `windows.ordered` that is not `id` and is shown; it becomes the
   *   history head.
   * - If no such window exists, `focused` becomes None.
   */
  def unfocus(id: WindowId, windows: WindowList): FocusModel =
    val rest = history.filterNot(_ == id)
    if focused != Some(id) then copy(history = rest)
    else
      val next = windows.ordered
        .find(wid => wid != id && windows.get(wid).exists(_.shown))
      FocusModel(next, next.fold(rest)(FocusModel.push(_, rest)))

  /**
   * The most recent history entry other than the focused window that is
   * still shown in `windows`: the target of `Super+Tab` (awesome
   * `awful.client.focus.history.previous()`).
   */
  def previous(windows: WindowList): Option[WindowId] =
    history.find(id => !focused.contains(id) && windows.get(id).exists(_.shown))

object FocusModel:
  val empty: FocusModel = FocusModel(None)

  /** History entries kept per workspace. */
  val HistoryLimit: Int = 32

  private def push(id: WindowId, history: List[WindowId]): List[WindowId] =
    (id :: history.filterNot(_ == id)).take(HistoryLimit)
