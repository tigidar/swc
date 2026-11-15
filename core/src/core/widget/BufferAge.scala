package core.widget

import core.geometry.Rect

/**
 * Buffer-age damage for a surface that flips between [[BufferAge.Buffers]]
 * `wl_shm` buffers (agentica-window design §4 "Damage/redraw"). `stale(i)` is the union
 * of the rects changed since buffer `i` was last presented; `None` = never presented,
 * so all of `full` is stale. Rects are in the buffer's pixels.
 */
final case class BufferAge(full: Rect, stale: Vector[Option[Vector[Rect]]]):

  /**
   * One present into buffer `acquired` after `dirty` changed: its accumulated rects plus
   * `dirty` are what to repaint and to damage; every other buffer accumulates `dirty`.
   * An index that is no buffer plans the full rect and keeps the state.
   */
  def plan(dirty: Vector[Rect], acquired: Int): BufferAge.Plan =
    if acquired < 0 || acquired >= stale.length then BufferAge.Plan(Vector(full), Vector(full), this)
    else
      val rects = stale(acquired).fold(Vector(full))(old => BufferAge.merged(old ++ dirty, full))
      val next = stale.zipWithIndex.map {
        case (_, i) if i == acquired => Some(Vector.empty)
        case (old, _)                => old.map(o => BufferAge.merged(o ++ dirty, full))
      }
      BufferAge.Plan(rects, rects, copy(stale = next))

object BufferAge:

  /** The toplevel's buffer pair (`tl_bufs` in `strut_helpers.c`). */
  val Buffers = 2

  /** `raster`: what to repaint in the acquired buffer; `damage`: what to damage on the surface; `next`: the state after the present. */
  final case class Plan(raster: Vector[Rect], damage: Vector[Rect], next: BufferAge)

  /** No buffer presented yet: the first present of each is the full rect. */
  def fresh(full: Rect): BufferAge = BufferAge(full, Vector.fill(Buffers)(None))

  /** `rects` cut to `full`, without the empty ones, the repeats and those another one covers. */
  def merged(rects: Vector[Rect], full: Rect): Vector[Rect] =
    val cut = rects.flatMap(_.intersect(full)).distinct
    cut.filterNot(r => cut.exists(o => o != r && o.intersect(r).contains(r)))
