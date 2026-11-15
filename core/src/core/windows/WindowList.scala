package core.windows

/**
 * Immutable ordered collection of compositor windows.
 *
 * `stateMap` provides O(1) lookup by WindowId.
 * `insertionOrder` tracks the order in which windows were added,
 * newest first — matching the `windows: List[Ptr[...]]` semantics
 * in the original compositor shell (prepend on add).
 */
case class WindowList private (
  private val stateMap:       Map[WindowId, WindowState],
  private val insertionOrder: List[WindowId]
):

  /** Add a window. If a window with the same id already exists it is replaced. */
  def add(w: WindowState): WindowList =
    val newOrder =
      if stateMap.contains(w.id) then insertionOrder
      else w.id :: insertionOrder
    WindowList(stateMap + (w.id -> w), newOrder)

  /** Remove a window by id. No-op if the id is not present. */
  def remove(id: WindowId): WindowList =
    if !stateMap.contains(id) then this
    else WindowList(stateMap - id, insertionOrder.filterNot(_ == id))

  /**
   * Update the `mapped` flag for an existing window.
   * No-op if the id is not present.
   */
  def setMapped(id: WindowId, mapped: Boolean): WindowList =
    stateMap.get(id) match
      case None    => this
      case Some(s) => WindowList(stateMap + (id -> s.copy(mapped = mapped)), insertionOrder)

  /**
   * Exchange `id` with the mapped window `delta` steps away (wrapping) in
   * the mapped sub-order of `ordered` (awesome `client.swap.byidx`).
   * Unmapped and minimized windows keep their places. Unchanged when `id` is absent or
   * unmapped, or fewer than two windows are mapped.
   */
  def swapByIdx(id: WindowId, delta: Int): WindowList =
    val mapped = insertionOrder.filter(i => stateMap.get(i).exists(_.shown))
    val idx    = mapped.indexOf(id)
    if idx < 0 || mapped.size < 2 then this
    else
      swap(id, mapped(Math.floorMod(idx + delta, mapped.size)))

  /**
   * Exchange `id` with the master, the first mapped window of `ordered`
   * (awesome `c:swap(awful.client.getmaster())`). Unchanged when
   * `id` is absent, unmapped, or already the master.
   */
  def swapToMaster(id: WindowId): WindowList =
    if !stateMap.get(id).exists(_.shown) then this
    else insertionOrder.find(i => stateMap.get(i).exists(_.shown)).fold(this)(swap(id, _))

  private def swap(id: WindowId, other: WindowId): WindowList =
    if other == id then this
    else WindowList(stateMap, insertionOrder.map(i => if i == id then other else if i == other then id else i))

  /** Look up a window by id. */
  def get(id: WindowId): Option[WindowState] = stateMap.get(id)

  /** Window ids in insertion order, newest first. */
  def ordered: List[WindowId] = insertionOrder

  /** Number of windows currently in the list. */
  def size: Int = stateMap.size

object WindowList:
  val empty: WindowList = WindowList(Map.empty, Nil)
