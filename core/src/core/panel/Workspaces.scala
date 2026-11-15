package core.panel

import core.geometry.{Rect, Size}
import swc.ipc.OutputStatusInfo
import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * The workspace indicator and focused-window title, from one
 * output's `OutputStatusInfo`. Colours stay off the clock's `cd d6 f4` and
 * the accent's `89 b4 fa` so the headless pixel checks keep counting only
 * those widgets.
 */
object Workspaces:

  private val Font: CellFont = Clock.Font

  private val ActiveFg   = Colour.argb(0xFFF9E2AFL) // yellow: the active workspace
  private val OccupiedFg = Colour.argb(0xFFA6ADC8L) // subdued: occupied, not active
  private val TitleFg    = Colour.argb(0xFFBAC2DEL)

  /** Longest title drawn, in cells; a longer one ends in `...`. */
  val TitleMax: Int = 48

  /** The workspaces to draw: occupied ∪ active, ascending, each flagged active or not. */
  def cells(o: OutputStatusInfo): Vector[(Int, Boolean)] =
    (o.occupiedWorkspaces.toSet + o.activeWorkspace).toVector.sorted.map(w => (w, w == o.activeWorkspace))

  /** One cell's text: `[3]` for the active workspace, ` 2 ` for any other. */
  def label(workspace: Int, active: Boolean): String =
    if active then s"[$workspace]" else s" $workspace "

  /** The text form of the whole indicator, e.g. ` 1 [3] 5 `. */
  def compact(o: OutputStatusInfo): String =
    cells(o).map(label.tupled).mkString

  /** The focused window's title, truncated to [[TitleMax]] cells; `""` with no focused window. */
  def title(o: OutputStatusInfo): String =
    o.focusedWindowTitle.map(_.trim).filter(_.nonEmpty) match
      case None                         => ""
      case Some(t) if t.length <= TitleMax => t
      case Some(t)                      => t.take(TitleMax - 3) + "..."

  /**
   * Each cell's rectangle in the widget's own coordinates, in
   * [[cells]] order — the click targets of a workspace switch. Adjacent,
   * disjoint, and together exactly the widget's extent.
   */
  def cellRects(o: OutputStatusInfo): Vector[(Int, Rect)] =
    val cs     = cells(o)
    val widths = cs.map((w, a) => Font.textSize(label(w, a)).w)
    cs.zip(widths.scanLeft(0)(_ + _)).zip(widths).map { case (((w, _), x), cw) => (w, Rect(x, 0, cw, Font.h)) }

  /** Each workspace cell as its own text run, the active one in [[ActiveFg]]. */
  val widget: Widget[OutputStatusInfo] = o =>
    val draws = cells(o).zip(cellRects(o)).map { case ((w, a), (_, r)) =>
      Draw.Text(r.x, 0, label(w, a), Style(if a then ActiveFg else OccupiedFg))
    }
    (Size(cellRects(o).map(_._2.w).sum, Font.h), draws)

  val titleWidget: Widget[String] = s =>
    (Font.textSize(s), Vector(Draw.Text(0, 0, s, Style(TitleFg))))
