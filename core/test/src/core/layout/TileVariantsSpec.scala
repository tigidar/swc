package core.layout

import munit.FunSuite
import core.geometry.Rect
import core.windows.{WindowId, WindowList, WindowState}

/**
 * awesome's `tile.left`, `tile.bottom`, `tile.top`. Each is named
 * after the side its stack goes to: tile.left has the master column on the
 * right, tile.bottom the master row on top, tile.top the master row at the
 * bottom. Master ratio and master count apply as in `tile`.
 */
class TileVariantsSpec extends FunSuite:

  private val usable = Rect(100, 20, 1820, 1060)
  private val cfg    = MasterStackConfig.default   // 0.55, 1

  private def win(id: Long) = WindowState(WindowId(id), mapped = true, None, None, Rect(0, 0, 0, 0))

  private val three = WindowList.empty.add(win(1)).add(win(2)).add(win(3))
  private val List(m, s1, s2) = three.ordered: @unchecked

  private def arrange(k: LayoutKind, c: MasterStackConfig = cfg, ws: WindowList = three) =
    WorkspaceLayout.arrange(k, c, ws, usable)

  test("tile: master column left, stack right (unchanged)") {
    assertEquals(arrange(LayoutKind.Tile), Map(
      m  -> Rect(100, 20, 1001, 1060),
      s1 -> Rect(1101, 20, 819, 530),
      s2 -> Rect(1101, 550, 819, 530)))
  }

  test("tile.left: master column right, stack left") {
    assertEquals(arrange(LayoutKind.TileLeft), Map(
      m  -> Rect(919, 20, 1001, 1060),
      s1 -> Rect(100, 20, 819, 530),
      s2 -> Rect(100, 550, 819, 530)))
  }

  test("tile.bottom: master row on top, stack row below, side by side") {
    assertEquals(arrange(LayoutKind.TileBottom), Map(
      m  -> Rect(100, 20, 1820, 583),
      s1 -> Rect(100, 603, 910, 477),
      s2 -> Rect(1010, 603, 910, 477)))
  }

  test("tile.top: master row at the bottom, stack row above, side by side") {
    assertEquals(arrange(LayoutKind.TileTop), Map(
      m  -> Rect(100, 497, 1820, 583),
      s1 -> Rect(100, 20, 910, 477),
      s2 -> Rect(1010, 20, 910, 477)))
  }

  test("master ratio applies: 0.25 is the master's share of the width / height") {
    val c = MasterStackConfig(0.25, 1)
    assertEquals(arrange(LayoutKind.TileLeft, c)(m),   Rect(1465, 20, 455, 1060))
    assertEquals(arrange(LayoutKind.TileBottom, c)(m), Rect(100, 20, 1820, 265))
    assertEquals(arrange(LayoutKind.TileTop, c)(m),    Rect(100, 815, 1820, 265))
  }

  test("master count applies: two masters share the master area") {
    val c = MasterStackConfig(0.55, 2)
    assertEquals(arrange(LayoutKind.TileLeft, c), Map(
      m  -> Rect(919, 20, 1001, 530),
      s1 -> Rect(919, 550, 1001, 530),
      s2 -> Rect(100, 20, 819, 1060)))
    assertEquals(arrange(LayoutKind.TileBottom, c), Map(
      m  -> Rect(100, 20, 910, 583),
      s1 -> Rect(1010, 20, 910, 583),
      s2 -> Rect(100, 603, 1820, 477)))
    assertEquals(arrange(LayoutKind.TileTop, c), Map(
      m  -> Rect(100, 497, 910, 583),
      s1 -> Rect(1010, 497, 910, 583),
      s2 -> Rect(100, 20, 1820, 477)))
  }

  test("one window fills the usable area in every tile variant") {
    val one = WindowList.empty.add(win(1))
    for k <- List(LayoutKind.TileLeft, LayoutKind.TileBottom, LayoutKind.TileTop) do
      assertEquals(arrange(k, ws = one), Map(WindowId(1L) -> usable), k.toString)
  }

  test("every tile variant covers the usable area exactly, no overlap, for 1..7 windows and counts 1..3") {
    for
      k     <- List(LayoutKind.Tile, LayoutKind.TileLeft, LayoutKind.TileBottom, LayoutKind.TileTop)
      n     <- 1 to 7
      count <- 1 to 3
    do
      val ws    = (1 to n).foldLeft(WindowList.empty)((l, i) => l.add(win(i.toLong)))
      val rects = arrange(k, MasterStackConfig(0.6, count), ws).values.toList
      assertEquals(rects.size, n)
      assertEquals(rects.map(r => r.w.toLong * r.h).sum, usable.w.toLong * usable.h, s"$k n=$n count=$count")
      rects.foreach { r =>
        assert(r.x >= usable.x && r.y >= usable.y &&
               r.x + r.w <= usable.x + usable.w && r.y + r.h <= usable.y + usable.h, s"$k $r")
      }
      for (a, i) <- rects.zipWithIndex; b <- rects.drop(i + 1) do
        val overlap = a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h
        assert(!overlap, s"$k n=$n count=$count: $a overlaps $b")
  }

  test("floating and maximized windows stay out of the tile variants") {
    val ws = WindowList.empty.add(win(1)).add(win(2).copy(floating = true))
    for k <- List(LayoutKind.TileLeft, LayoutKind.TileBottom, LayoutKind.TileTop) do
      assertEquals(arrange(k, ws = ws), Map(WindowId(1L) -> usable), k.toString)
  }

  test("each variant is a pure Layout: WorkspaceLayout(kind, config)") {
    for k <- List(LayoutKind.TileLeft, LayoutKind.TileBottom, LayoutKind.TileTop) do
      val l: Layout = WorkspaceLayout(k, cfg)
      assertEquals(l.arrange(three, usable), arrange(k), k.toString)
  }

  test("isTile: the four tile layouts, not max or floating") {
    assertEquals(LayoutKind.values.toList.filter(_.isTile),
      List(LayoutKind.Tile, LayoutKind.TileLeft, LayoutKind.TileBottom, LayoutKind.TileTop))
  }
