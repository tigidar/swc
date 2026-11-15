package core.layout

import munit.FunSuite
import core.geometry.Rect
import core.windows.{Maximize, WindowId, WindowList, WindowState}

/**
 * awesome's `fair` (name `fairv`) and `fair.horizontal` (`fairh`).
 * A grid of rows = ceil(sqrt n), cols = ceil(n / rows) (two windows: 1 x 2);
 * `fair` fills columns top to bottom, the last column holds the remainder
 * and its cells stretch to the full height; `fair.horizontal` is the same
 * transposed (rows filled left to right). Master ratio and count do not apply.
 */
class FairLayoutSpec extends FunSuite:

  private val usable = Rect(100, 20, 1820, 1060)
  private val cfg    = MasterStackConfig.default

  private def win(id: Long, floating: Boolean = false, maximized: Option[Maximize] = None) =
    WindowState(WindowId(id), mapped = true, None, None, Rect(0, 0, 0, 0), floating = floating, maximized = maximized)

  /** `add` puts the newest first; added n..1, the client order is 1..n. */
  private def wins(n: Int) = (n to 1 by -1).foldLeft(WindowList.empty)((l, i) => l.add(win(i.toLong)))
  private def id(i: Int)   = WindowId(i.toLong)

  private def arrange(k: LayoutKind, n: Int, c: MasterStackConfig = cfg) =
    WorkspaceLayout.arrange(k, c, wins(n), usable)

  private val fairs = List(LayoutKind.Fair, LayoutKind.FairHorizontal)

  test("one window fills the usable area") {
    for k <- fairs do assertEquals(arrange(k, 1), Map(id(1) -> usable), k.toString)
  }

  test("fair, two windows: side by side") {
    assertEquals(arrange(LayoutKind.Fair, 2), Map(
      id(1) -> Rect(100, 20, 910, 1060),
      id(2) -> Rect(1010, 20, 910, 1060)))
  }

  test("fair.horizontal, two windows: stacked") {
    assertEquals(arrange(LayoutKind.FairHorizontal, 2), Map(
      id(1) -> Rect(100, 20, 1820, 530),
      id(2) -> Rect(100, 550, 1820, 530)))
  }

  test("fair, three windows: left column of two, the third the full height on the right") {
    assertEquals(arrange(LayoutKind.Fair, 3), Map(
      id(1) -> Rect(100, 20, 910, 530),
      id(2) -> Rect(100, 550, 910, 530),
      id(3) -> Rect(1010, 20, 910, 1060)))
  }

  test("fair.horizontal, three windows: top row of two, the third the full width below") {
    assertEquals(arrange(LayoutKind.FairHorizontal, 3), Map(
      id(1) -> Rect(100, 20, 910, 530),
      id(2) -> Rect(1010, 20, 910, 530),
      id(3) -> Rect(100, 550, 1820, 530)))
  }

  test("four windows: a 2 x 2 grid in both, filled by columns (fair) or rows (fair.horizontal)") {
    val (tl, bl, tr, br) =
      (Rect(100, 20, 910, 530), Rect(100, 550, 910, 530), Rect(1010, 20, 910, 530), Rect(1010, 550, 910, 530))
    assertEquals(arrange(LayoutKind.Fair, 4), Map(id(1) -> tl, id(2) -> bl, id(3) -> tr, id(4) -> br))
    assertEquals(arrange(LayoutKind.FairHorizontal, 4), Map(id(1) -> tl, id(2) -> tr, id(3) -> bl, id(4) -> br))
  }

  test("fair, five windows: columns of three and two") {
    val r = arrange(LayoutKind.Fair, 5)
    assertEquals(r(id(1)), Rect(100, 20, 910, 354))
    assertEquals(r(id(2)), Rect(100, 374, 910, 354))
    assertEquals(r(id(3)), Rect(100, 728, 910, 352))
    assertEquals(r(id(4)), Rect(1010, 20, 910, 530))
    assertEquals(r(id(5)), Rect(1010, 550, 910, 530))
  }

  test("cells cover the usable area exactly, no overlap, for 1..9 windows") {
    for k <- fairs; n <- 1 to 9 do
      val rects = arrange(k, n).values.toList
      assertEquals(rects.size, n, s"$k n=$n")
      assertEquals(rects.map(r => r.w.toLong * r.h).sum, usable.w.toLong * usable.h, s"$k n=$n")
      rects.foreach { r =>
        assert(r.w > 0 && r.h > 0 &&
               r.x >= usable.x && r.y >= usable.y &&
               r.x + r.w <= usable.x + usable.w && r.y + r.h <= usable.y + usable.h, s"$k n=$n $r")
      }
      for (a, i) <- rects.zipWithIndex; b <- rects.drop(i + 1) do
        val overlap = a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h
        assert(!overlap, s"$k n=$n: $a overlaps $b")
  }

  test("master ratio and count do not change the grid") {
    for k <- fairs; n <- 1 to 9 do
      assertEquals(arrange(k, n, MasterStackConfig(0.25, 3)), arrange(k, n), s"$k n=$n")
  }

  test("floating and maximized windows stay out of the grid") {
    val ws = WindowList.empty.add(win(1)).add(win(2, floating = true)).add(win(3, maximized = Some(Maximize.Both)))
    for k <- fairs do
      assertEquals(WorkspaceLayout.arrange(k, cfg, ws, usable), Map(id(1) -> usable), k.toString)
  }

  test("isTile is false: master width/count chords do not act in fair") {
    for k <- fairs do assert(!k.isTile, k.toString)
  }

  test("raised: nothing in fair") {
    for k <- fairs do assertEquals(WorkspaceLayout.raised(k, wins(3), Some(id(2))), None, k.toString)
  }
