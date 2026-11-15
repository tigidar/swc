package core.windows

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen
import core.geometry.Rect

/**
 * [[WindowList.swapByIdx]] exchanges a window with its mapped
 * neighbour `delta` steps away (wrapping), awesome `client.swap.byidx`.
 */
class WindowSwapSpec extends ScalaCheckSuite:

  private def mk(id: Long, mapped: Boolean): WindowState =
    WindowState(WindowId(id), mapped, title = None, appId = None, geometry = Rect(0, 0, 100, 100))

  /** A list of 0..8 windows, some unmapped; `add` prepends, so `ordered` is reversed. */
  private val genList: Gen[WindowList] =
    for
      n      <- Gen.choose(0, 8)
      mapped <- Gen.listOfN(n, Gen.frequency(4 -> true, 1 -> false))
    yield mapped.zipWithIndex.foldLeft(WindowList.empty) { case (l, (m, i)) => l.add(mk(i.toLong + 1, m)) }

  private val genListAndId: Gen[(WindowList, WindowId)] =
    for
      l  <- genList
      id <- if l.ordered.isEmpty then Gen.const(WindowId(99L)) else Gen.oneOf(l.ordered)
    yield (l, id)

  private def mappedOrder(l: WindowList) = l.ordered.filter(id => l.get(id).exists(_.mapped))

  private def list(ids: Long*): WindowList =
    ids.reverse.foldLeft(WindowList.empty)((l, i) => l.add(mk(i, mapped = true)))

  property("swap next then previous is the identity") {
    forAll(genListAndId) { case (l, id) => assertEquals(l.swapByIdx(id, 1).swapByIdx(id, -1).ordered, l.ordered) }
  }

  property("swap previous then next is the identity") {
    forAll(genListAndId) { case (l, id) => assertEquals(l.swapByIdx(id, -1).swapByIdx(id, 1).ordered, l.ordered) }
  }

  property("the multiset of windows and their states is unchanged") {
    forAll(genListAndId, Gen.oneOf(1, -1)) { case ((l, id), d) =>
      val r = l.swapByIdx(id, d)
      assertEquals(r.ordered.sortBy(WindowId.value), l.ordered.sortBy(WindowId.value))
      assertEquals(r.ordered.map(r.get), r.ordered.map(l.get))
    }
  }

  property("unmapped windows keep their positions") {
    forAll(genListAndId, Gen.oneOf(1, -1)) { case ((l, id), d) =>
      val r = l.swapByIdx(id, d)
      l.ordered.zip(r.ordered).foreach { (a, b) =>
        if !l.get(a).exists(_.mapped) then assertEquals(b, a)
      }
    }
  }

  test("next moves the window one place on, previous one place back") {
    assertEquals(list(1, 2, 3).swapByIdx(WindowId(1L), 1).ordered.map(WindowId.value), List(2L, 1L, 3L))
    assertEquals(list(1, 2, 3).swapByIdx(WindowId(3L), -1).ordered.map(WindowId.value), List(1L, 3L, 2L))
  }

  test("both directions wrap") {
    assertEquals(list(1, 2, 3).swapByIdx(WindowId(3L), 1).ordered.map(WindowId.value), List(3L, 2L, 1L))
    assertEquals(list(1, 2, 3).swapByIdx(WindowId(1L), -1).ordered.map(WindowId.value), List(3L, 2L, 1L))
  }

  test("an unmapped window in between is skipped") {
    val l = list(1, 2, 3).setMapped(WindowId(2L), mapped = false)
    assertEquals(l.swapByIdx(WindowId(1L), 1).ordered.map(WindowId.value), List(3L, 2L, 1L))
  }

  test("unknown id, unmapped id, or a single mapped window: unchanged") {
    val l = list(1, 2).setMapped(WindowId(2L), mapped = false)
    assertEquals(l.swapByIdx(WindowId(1L), 1), l)
    assertEquals(l.swapByIdx(WindowId(2L), 1), l)
    assertEquals(list(1, 2).swapByIdx(WindowId(9L), 1), list(1, 2))
  }

  // ── swapToMaster ────────────────────────────────────────────────────

  property("swapToMaster puts the window first among the mapped windows") {
    forAll(genListAndId) { case (l, id) =>
      if l.get(id).exists(_.mapped) then assertEquals(mappedOrder(l.swapToMaster(id)).headOption, Some(id))
      else assertEquals(l.swapToMaster(id), l)
    }
  }

  property("swapToMaster is swapByIdx with the master: multiset and unmapped places kept") {
    forAll(genListAndId) { case (l, id) =>
      val r = l.swapToMaster(id)
      assertEquals(r.ordered.sortBy(WindowId.value), l.ordered.sortBy(WindowId.value))
      l.ordered.zip(r.ordered).foreach { (a, b) =>
        if !l.get(a).exists(_.mapped) then assertEquals(b, a)
      }
    }
  }

  test("swapToMaster exchanges the window with the first one, the rest stay") {
    assertEquals(list(1, 2, 3, 4).swapToMaster(WindowId(3L)).ordered.map(WindowId.value), List(3L, 2L, 1L, 4L))
  }

  test("swapToMaster skips an unmapped first window") {
    val l = list(1, 2, 3).setMapped(WindowId(1L), mapped = false)
    assertEquals(l.swapToMaster(WindowId(3L)).ordered.map(WindowId.value), List(1L, 3L, 2L))
  }

  test("swapToMaster: already master, unknown or unmapped id: unchanged") {
    assertEquals(list(1, 2).swapToMaster(WindowId(1L)), list(1, 2))
    assertEquals(list(1, 2).swapToMaster(WindowId(9L)), list(1, 2))
    val l = list(1, 2).setMapped(WindowId(2L), mapped = false)
    assertEquals(l.swapToMaster(WindowId(2L)), l)
  }
