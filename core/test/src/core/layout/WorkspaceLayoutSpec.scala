package core.layout

import munit.FunSuite
import core.geometry.Rect
import core.windows.{Maximize, WindowId, WindowList, WindowState}

/** The per-workspace layouts tile, max and floating. */
class WorkspaceLayoutSpec extends FunSuite:

  private val usable = Rect(100, 20, 1820, 1060)
  private val cfg    = MasterStackConfig.default

  private def win(id: Long, floating: Boolean = false, maximized: Option[Maximize] = None) =
    WindowState(WindowId(id), mapped = true, None, None, Rect(0, 0, 0, 0), floating = floating, maximized = maximized)

  private val (a, b, c) = (WindowId(1L), WindowId(2L), WindowId(3L))
  private val three = WindowList.empty.add(win(1)).add(win(2)).add(win(3))

  test("cycle wraps both ways: tile -> tile.left -> tile.bottom -> tile.top -> fair -> fair.horizontal -> max -> floating -> tile") {
    import LayoutKind.*
    val order = List(Tile, TileLeft, TileBottom, TileTop, Fair, FairHorizontal, Max, Floating)
    order.zip(order.tail :+ Tile).foreach((k, next) => assertEquals(k.cycle(1), next))
    order.zip(Floating :: order.init).foreach((k, prev) => assertEquals(k.cycle(-1), prev))
  }

  test("names: awesome's layout names") {
    assertEquals(LayoutKind.values.toList.map(_.name),
      List("tile", "tileleft", "tilebottom", "tiletop", "fairv", "fairh", "max", "floating"))
  }

  test("Tile is MasterStackLayout") {
    assertEquals(WorkspaceLayout.arrange(LayoutKind.Tile, cfg, three, usable),
                 MasterStackLayout.arrange(cfg, three, usable))
  }

  test("Max: every tiled window fills the usable area") {
    assertEquals(WorkspaceLayout.arrange(LayoutKind.Max, cfg, three, usable),
                 Map(a -> usable, b -> usable, c -> usable))
  }

  test("Max leaves floating and maximized windows out") {
    val ws = WindowList.empty.add(win(1)).add(win(2, floating = true)).add(win(3, maximized = Some(Maximize.Both)))
    assertEquals(WorkspaceLayout.arrange(LayoutKind.Max, cfg, ws, usable), Map(a -> usable))
  }

  test("Floating arranges nothing") {
    assertEquals(WorkspaceLayout.arrange(LayoutKind.Floating, cfg, three, usable), Map.empty)
  }

  test("raised: the focused window in Max only") {
    assertEquals(WorkspaceLayout.raised(LayoutKind.Max, three, Some(b)), Some(b))
    assertEquals(WorkspaceLayout.raised(LayoutKind.Tile, three, Some(b)), None)
    assertEquals(WorkspaceLayout.raised(LayoutKind.Floating, three, Some(b)), None)
    assertEquals(WorkspaceLayout.raised(LayoutKind.Max, three, None), None)
  }

  test("floatingPosition: inside stays, outside goes to the usable corner, size kept") {
    assertEquals(WorkspaceLayout.floatingPosition(Rect(500, 300, 640, 480), usable), None)
    assertEquals(WorkspaceLayout.floatingPosition(Rect(0, 0, 640, 480), usable), Some(Rect(100, 20, 640, 480)))
    assertEquals(WorkspaceLayout.floatingPosition(Rect(3000, 300, 640, 480), usable), Some(Rect(100, 20, 640, 480)))
  }

  test("MaximizeLayout under Max: a maximized tiled window's base is the usable area") {
    val ws = WindowList.empty.add(win(1)).add(win(2, maximized = Some(Maximize.Vertical)))
    assertEquals(MaximizeLayout.arrange(cfg, ws, usable, Map.empty, LayoutKind.Max), Map(b -> usable))
  }

  test("MaximizeLayout under Floating: the recorded geometry is the base") {
    val ws   = WindowList.empty.add(win(1, maximized = Some(Maximize.Vertical)))
    val base = Rect(400, 300, 640, 480)
    assertEquals(MaximizeLayout.arrange(cfg, ws, usable, Map(a -> base), LayoutKind.Floating),
                 Map(a -> Rect(400, usable.y, 640, usable.h)))
  }
