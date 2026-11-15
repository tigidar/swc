package core.widget

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen
import core.geometry.{Point, Rect, Size}

class SlotLayoutSpec extends ScalaCheckSuite:

  private def box(w: Int, h: Int): Widget[Unit] = _ =>
    (Size(w, h), Vector(Draw.Rect(0, 0, w, h, Colour.argb(0xFFFFFFFFL))))

  test("horizontal: Start packs left, End packs right, Center centres; cross axis centred") {
    val slots = Vector(Slot(box(10, 20), Align.Start), Slot(box(30, 20), Align.End),
      Slot(box(20, 20), Align.Center), Slot(box(5, 20), Align.Start))
    val placed = SlotLayout.place(slots, (), Axis.Horizontal, Size(100, 32))
    assertEquals(placed.map(_.rect), Vector(Rect(0, 6, 10, 20), Rect(70, 6, 30, 20),
      Rect(40, 6, 20, 20), Rect(10, 6, 5, 20)))
    assertEquals(placed.map(_.index), Vector(0, 1, 2, 3))
    assertEquals(placed(1).draws, Vector(Draw.Rect(70, 6, 30, 20, Colour.argb(0xFFFFFFFFL))))
  }

  test("vertical: slots stack along Y, centred on X, content not rotated") {
    val slots = Vector(Slot(box(20, 32), Align.Start), Slot(box(20, 32), Align.End))
    val placed = SlotLayout.place(slots, (), Axis.Vertical, Size(32, 200))
    assertEquals(placed.map(_.rect), Vector(Rect(6, 0, 20, 32), Rect(6, 168, 20, 32)))
  }

  test("hitTest finds the slot under the point, None off every slot") {
    val slots = Vector(Slot(box(10, 32), Align.Start), Slot(box(10, 32), Align.End))
    val placed = SlotLayout.place(slots, (), Axis.Horizontal, Size(100, 32))
    assertEquals(SlotLayout.hitTest(placed, Point(5, 5)), Some(0))
    assertEquals(SlotLayout.hitTest(placed, Point(95, 31)), Some(1))
    assertEquals(SlotLayout.hitTest(placed, Point(50, 5)), None)
    assertEquals(SlotLayout.hitTest(placed, Point(-1, -1)), None)
  }

  /** Disjoint rects: cut the X axis into consecutive cells, each a rect or a gap. */
  private val disjoint: Gen[Vector[Placed]] =
    Gen.listOf(Gen.zip(Gen.choose(1, 20), Gen.choose(0, 10), Gen.choose(1, 40))).map { cells =>
      cells.scanLeft((0, Option.empty[Rect])) { case ((x, _), (w, gap, h)) =>
        (x + gap + w, Some(Rect(x + gap, 0, w, h)))
      }.flatMap(_._2).zipWithIndex.map((r, i) => Placed(i, r, Vector.empty)).toVector
    }

  property("hit-test is total and disjoint over non-overlapping slots") {
    forAll(disjoint, Gen.choose(-10, 400), Gen.choose(-10, 50)) { (placed, x, y) =>
      val p   = Point(x, y)
      val hit = SlotLayout.hitTest(placed, p) // total: never throws
      val all = placed.filter(_.rect.contains(p)).map(_.index)
      all.length <= 1 && hit == all.headOption
    }
  }

  property("place keeps every slot inside the cross axis and returns one Placed per slot") {
    forAll(Gen.listOf(Gen.zip(Gen.choose(0, 40), Gen.choose(0, 32), Gen.oneOf(Align.values.toSeq)))) { specs =>
      val slots  = specs.toVector.map((w, h, a) => Slot(box(w, h), a))
      val placed = SlotLayout.place(slots, (), Axis.Horizontal, Size(400, 32))
      placed.map(_.index) == slots.indices.toVector &&
        placed.forall(p => p.rect.y >= 0 && p.rect.y + p.rect.h <= 32)
    }
  }
