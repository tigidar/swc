package core.widget

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Test}
import org.scalacheck.Prop.*

import core.geometry.Rect

/** Buffer-age damage over two buffers never leaves a stale pixel. */
class BufferAgeSpec extends ScalaCheckSuite:

  override def scalaCheckTestParameters: Test.Parameters = super.scalaCheckTestParameters.withMinSuccessfulTests(200)

  private val (w, h) = (12, 8)
  private val full = Rect(0, 0, w, h)

  /** Rects on and off the buffer: `plan` cuts them to it. */
  private val rect: Gen[Rect] =
    for
      x  <- Gen.choose(-2, w)
      y  <- Gen.choose(-2, h)
      rw <- Gen.choose(0, w + 2)
      rh <- Gen.choose(0, h + 2)
    yield Rect(x, y, rw, rh)

  /** One frame: what changed since the last one, and the buffer the compositor has released. */
  private val frames: Gen[List[(Vector[Rect], Int)]] =
    Gen.listOf(Gen.zip(Gen.listOf(rect).map(_.toVector), Gen.choose(0, BufferAge.Buffers - 1)))

  private def cells(r: Rect): Seq[Int] =
    r.intersect(full).toSeq.flatMap(c => for y <- c.y until c.y + c.h; x <- c.x until c.x + c.w yield y * w + x)

  /**
   * The model: `content` is the version of every cell of the window, bumped by a change; each buffer holds
   * the version it was last painted with (-1 = never). A present repaints `raster` only; after it the
   * presented buffer must hold the window's content everywhere, and so must the screen where `damage` says
   * it changed — the cells outside `damage` are what the last presented buffer already showed.
   */
  property("after any sequence of region changes the presented buffer holds no stale pixel") {
    forAll(frames) { fs =>
      val content = Array.fill(w * h)(0)
      val buffers = Array.fill(BufferAge.Buffers)(Array.fill(w * h)(-1))
      val screen = Array.fill(w * h)(-1)
      var age = BufferAge.fresh(full)
      fs.foreach { (dirty, acquired) =>
        dirty.flatMap(cells).distinct.foreach(i => content(i) += 1)
        val plan = age.plan(dirty, acquired)
        age = plan.next
        plan.raster.flatMap(cells).foreach(i => buffers(acquired)(i) = content(i))
        plan.damage.flatMap(cells).foreach(i => screen(i) = buffers(acquired)(i))
        assertEquals(buffers(acquired).toVector, content.toVector, s"buffer $acquired after $dirty")
        assertEquals(screen.toVector, content.toVector, s"screen after $dirty")
        assert((plan.raster ++ plan.damage).forall(r => r.intersect(full).contains(r) && !r.isEmpty), plan)
      }
    }
  }

  test("a never-presented buffer is the full rect, whatever changed") {
    val first = BufferAge.fresh(full).plan(Vector(Rect(1, 1, 2, 2)), 0)
    assertEquals(first.raster, Vector(full))
    assertEquals(first.damage, Vector(full))
    val second = first.next.plan(Vector.empty, 1)
    assertEquals(second.raster, Vector(full))
    assertEquals(second.next.plan(Vector.empty, 0).raster, Vector.empty)
  }

  test("each buffer repaints what changed since its own last present") {
    val a = Rect(0, 0, 4, 4)
    val b = Rect(6, 2, 3, 3)
    val both = BufferAge.fresh(full).plan(Vector.empty, 0).next.plan(Vector.empty, 1).next
    val one = both.plan(Vector(a), 0)
    assertEquals(one.raster, Vector(a))
    val two = one.next.plan(Vector(b), 1)
    assertEquals(two.raster.toSet, Set(a, b))
    assertEquals(two.next.plan(Vector(a), 0).raster.toSet, Set(a, b))
    assertEquals(two.next.plan(Vector(full, a), 1).raster, Vector(full))
  }

  test("an index that is no buffer plans the full rect and keeps the state") {
    val age = BufferAge.fresh(full).plan(Vector.empty, 0).next
    assertEquals(age.plan(Vector.empty, -1), BufferAge.Plan(Vector(full), Vector(full), age))
  }
