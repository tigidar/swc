package core.windows

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen
import core.geometry.Rect

/**
 * [[FocusModel]] keeps a per-workspace focus history, most recent
 * first, bounded, closed windows removed; [[FocusModel.previous]] is the
 * `Super+Tab` target.
 */
class FocusHistorySpec extends ScalaCheckSuite:

  private def mk(id: Long, mapped: Boolean = true): WindowState =
    WindowState(WindowId(id), mapped, title = None, appId = None, geometry = Rect(0, 0, 100, 100))

  private def list(ids: Long*): WindowList =
    ids.reverse.foldLeft(WindowList.empty)((l, i) => l.add(mk(i)))

  private def w(i: Long) = WindowId(i)

  private def focusAll(fm: FocusModel, l: WindowList, ids: Long*): FocusModel =
    ids.foldLeft(fm)((f, i) => f.focus(w(i), l))

  test("focus puts the window at the head, most recent first, no duplicates") {
    val l  = list(1, 2, 3)
    val fm = focusAll(FocusModel.empty, l, 1, 2, 3, 1)
    assertEquals(fm.focused, Some(w(1)))
    assertEquals(fm.history, List(w(1), w(3), w(2)))
  }

  test("focus on an unknown or unmapped window leaves the history alone") {
    val l  = list(1).add(mk(2, mapped = false))
    val fm = focusAll(FocusModel.empty, l, 1)
    assertEquals(fm.focus(w(2), l), fm)
    assertEquals(fm.focus(w(9), l), fm)
  }

  test("previous is the second entry, and toggles between the two latest") {
    val l  = list(1, 2, 3)
    val fm = focusAll(FocusModel.empty, l, 1, 2, 3)
    assertEquals(fm.previous(l), Some(w(2)))
    val back = fm.focus(w(2), l)
    assertEquals(back.previous(l), Some(w(3)))
    assertEquals(back.focus(w(3), l).previous(l), Some(w(2)))
  }

  test("previous: nothing before the only entry; empty history") {
    val l = list(1)
    assertEquals(focusAll(FocusModel.empty, l, 1).previous(l), None)
    assertEquals(FocusModel.empty.previous(l), None)
  }

  test("unfocus of the focused window drops it; the new focus heads the history") {
    val l  = list(1, 2, 3)
    val fm = focusAll(FocusModel.empty, l, 3, 2)
    val wl = l.setMapped(w(2), false)
    val un = fm.unfocus(w(2), wl)
    assertEquals(un.focused, Some(w(1)))   // first mapped in order
    assertEquals(un.history, List(w(1), w(3)))
  }

  test("unfocus (close) of a background window drops it, focus unchanged") {
    val l  = list(1, 2, 3)
    val fm = focusAll(FocusModel.empty, l, 1, 2, 3)
    val un = fm.unfocus(w(2), l.remove(w(2)))
    assertEquals(un.focused, Some(w(3)))
    assertEquals(un.history, List(w(3), w(1)))
    assertEquals(un.previous(l.remove(w(2))), Some(w(1)))
  }

  test("unfocus of the last window empties focus and history") {
    val l  = list(1)
    val un = focusAll(FocusModel.empty, l, 1).unfocus(w(1), l.remove(w(1)))
    assertEquals(un, FocusModel(None, Nil))
  }

  test(s"history is bounded to ${FocusModel.HistoryLimit}") {
    val n  = FocusModel.HistoryLimit + 10
    val l  = list((1L to n.toLong)*)
    val fm = focusAll(FocusModel.empty, l, (1L to n.toLong)*)
    assertEquals(fm.history.size, FocusModel.HistoryLimit)
    assertEquals(fm.history.head, w(n.toLong))
  }

  private val genFocusSeq: Gen[List[Long]] = Gen.listOf(Gen.choose(1L, 6L))

  property("after focus steps: head == focused, distinct, bounded") {
    val l = list(1, 2, 3, 4, 5, 6)
    forAll(genFocusSeq) { ids =>
      val fm = focusAll(FocusModel.empty, l, ids*)
      assertEquals(fm.history.headOption, fm.focused)
      assertEquals(fm.history.distinct, fm.history)
      assert(fm.history.size <= FocusModel.HistoryLimit)
    }
  }

  property("previous then previous returns to the starting window") {
    val l = list(1, 2, 3, 4, 5, 6)
    forAll(genFocusSeq) { ids =>
      val fm = focusAll(FocusModel.empty, l, ids*)
      fm.previous(l) match
        case None => assert(fm.history.distinct.size <= 1)
        case Some(p) =>
          val back = fm.focus(p, l)
          assertEquals(back.previous(l).flatMap(q => back.focus(q, l).focused), fm.focused)
    }
  }
