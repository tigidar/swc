package core.widget

import core.geometry.{Point, Rect, Size}

/** Where a slot sits along the layout axis. */
enum Align:
  case Start, Center, End

/** The axis slots stack along: a horizontal panel's long axis is X, a vertical one's Y. */
enum Axis:
  case Horizontal, Vertical

/** A widget and its alignment along one axis (the panel-surface §4 model). */
final case class Slot[S](widget: Widget[S], align: Align)

/** A slot after layout: its index in the input, its rectangle and its draws in buffer coordinates. */
final case class Placed(index: Int, rect: Rect, draws: Vector[Draw])

/**
 * One-axis slot layout. Start slots pack from the axis origin, End slots
 * pack back from its end (in input order), Center slots pack as one group
 * centred on the axis. Every slot is centred on the cross axis — text stays
 * horizontal in a vertical panel, slots stack along the long axis.
 * Crowded groups may overlap; nothing is dropped.
 */
object SlotLayout:

  def place[S](slots: Vector[Slot[S]], state: S, axis: Axis, extent: Size): Vector[Placed] =
    val measured = slots.map(s => s.widget(state))
    def along(sz: Size): Int = if axis == Axis.Horizontal then sz.w else sz.h
    def cross(sz: Size): Int = if axis == Axis.Horizontal then sz.h else sz.w
    val length = along(extent)
    val thick  = cross(extent)

    def group(a: Align) = slots.indices.filter(i => slots(i).align == a).toVector
    def total(ix: Vector[Int]) = ix.map(i => along(measured(i)._1)).sum

    def offsets(ix: Vector[Int], start: Int): Vector[(Int, Int)] =
      ix.zip(ix.scanLeft(start)((pos, i) => pos + along(measured(i)._1)))

    val start  = offsets(group(Align.Start), 0)
    val center = offsets(group(Align.Center), (length - total(group(Align.Center))) / 2)
    val end    = offsets(group(Align.End), length - total(group(Align.End)))

    (start ++ center ++ end).sortBy(_._1).map { (i, pos) =>
      val (size, draws) = measured(i)
      val off = (thick - cross(size)) / 2
      val (x, y) = if axis == Axis.Horizontal then (pos, off) else (off, pos)
      Placed(i, Rect(x, y, size.w, size.h), draws.map(_.translate(x, y)))
    }

  /** Every placed slot's draws, in slot order. */
  def draws(placed: Vector[Placed]): Vector[Draw] = placed.flatMap(_.draws)

  /**
   * The slot under `p` (the pure part of the pointer routing).
   * Total: `None` off every slot; over overlapping slots the first wins.
   */
  def hitTest(placed: Vector[Placed], p: Point): Option[Int] =
    placed.find(_.rect.contains(p)).map(_.index)
