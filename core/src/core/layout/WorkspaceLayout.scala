package core.layout

import core.geometry.Rect
import core.windows.{WindowId, WindowList}

/**
 * Geometry of a workspace's tiled windows under its [[LayoutKind]].
 * Tiled = shown, not floating, not fullscreen, not maximized
 * ([[MasterStackLayout.tiled]]); floating and maximized windows are placed
 * elsewhere in every layout.
 *
 * The tile variants (awesome `tile.left/bottom/top`) are the
 * master-stack layout mirrored and/or transposed: `TileLeft` puts the master
 * column on the right and the stack on the left, `TileBottom` the master row
 * on top and the stack row below, `TileTop` the master row at the bottom and
 * the stack above. In the row layouts the windows of a row sit side by side,
 * and the master ratio is the master row's share of the height.
 *
 * `Fair` / `FairHorizontal` are awesome's `fair` / `fair.horizontal`
 * ([[fair]]); master ratio and count do not apply.
 */
object WorkspaceLayout:

  def arrange(
    kind:      LayoutKind,
    config:    MasterStackConfig,
    windows:   WindowList,
    available: Rect
  ): Map[WindowId, Rect] =
    kind match
      case LayoutKind.Tile       => MasterStackLayout.arrange(config, windows, available)
      case LayoutKind.TileLeft   => mirror(MasterStackLayout.arrange(config, windows, available), available)
      case LayoutKind.TileBottom =>
        transpose(MasterStackLayout.arrange(config, windows, transpose(available)))
      case LayoutKind.TileTop    =>
        val t = transpose(available)
        transpose(mirror(MasterStackLayout.arrange(config, windows, t), t))
      case LayoutKind.Fair           => fair(MasterStackLayout.tiled(windows), available)
      case LayoutKind.FairHorizontal =>
        transpose(fair(MasterStackLayout.tiled(windows), transpose(available)))
      case LayoutKind.Max        => MasterStackLayout.tiled(windows).map(_ -> available).toMap
      case LayoutKind.Floating   => Map.empty

  /** The [[Layout]] of one kind under `config`. */
  def apply(kind: LayoutKind, config: MasterStackConfig): Layout =
    new Layout:
      def arrange(windows: WindowList, available: Rect): Map[WindowId, Rect] =
        WorkspaceLayout.arrange(kind, config, windows, available)

  /**
   * awesome `awful.layout.suit.fair` ("west"): rows = ceil(sqrt n), cols =
   * ceil(n / rows), two windows 1 x 2. Windows fill the columns top to bottom;
   * the last column holds the remainder, its cells sharing the full height.
   * Cells are ceil-sized, the last row / column takes what is left.
   */
  private def fair(ids: List[WindowId], area: Rect): Map[WindowId, Rect] =
    val n = ids.size
    if n == 0 then Map.empty
    else
      val rows = if n == 2 then 1 else Math.ceil(Math.sqrt(n.toDouble)).toInt
      val cols = (n + rows - 1) / rows
      def ceilDiv(a: Int, b: Int) = (a + b - 1) / b
      ids.zipWithIndex.map { (id, k) =>
        val row   = k % rows
        val col   = k / rows
        val lrows = if k >= rows * cols - rows then n - (rows * cols - rows) else rows
        val cellH = ceilDiv(area.h, lrows)
        val cellW = ceilDiv(area.w, cols)
        val (y, h) = if row == lrows - 1 then (cellH * row, area.h - cellH * row) else (cellH * row, cellH)
        val (x, w) = if col == cols - 1  then (cellW * col, area.w - cellW * col) else (cellW * col, cellW)
        id -> Rect(area.x + x, area.y + y, w, h)
      }.toMap

  /** Reflects each rect across the vertical centre line of `area`. */
  private def mirror(rects: Map[WindowId, Rect], area: Rect): Map[WindowId, Rect] =
    rects.view.mapValues(r => r.copy(x = 2 * area.x + area.w - r.x - r.w)).toMap

  /** Swaps the axes: columns become rows. */
  private def transpose(r: Rect): Rect = Rect(r.y, r.x, r.h, r.w)

  private def transpose(rects: Map[WindowId, Rect]): Map[WindowId, Rect] =
    rects.view.mapValues(transpose).toMap

  /**
   * `Floating` keeps each window where it is, but one whose top-left corner
   * lies outside `usable` (new on this output, or moved here from another)
   * goes to the corner of `usable`, its size unchanged.
   */
  def floatingPosition(current: Rect, usable: Rect): Option[Rect] =
    val inside = current.x >= usable.x && current.x < usable.x + usable.w &&
                 current.y >= usable.y && current.y < usable.y + usable.h
    if inside then None else Some(current.copy(x = usable.x, y = usable.y))

  /** The window the shell raises over the others: the focused one in `Max`. */
  def raised(kind: LayoutKind, windows: WindowList, focused: Option[WindowId]): Option[WindowId] =
    if kind != LayoutKind.Max then None
    else focused.filter(MasterStackLayout.tiled(windows).contains)
