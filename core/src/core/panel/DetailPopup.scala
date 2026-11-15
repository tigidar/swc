package core.panel

import core.geometry.{Rect, Size}
import core.widget.{CellFont, Colour, Draw, Style}

/**
 * Where the detail popup's layer surface goes: the
 * zwlr_layer_surface_v1 anchor bitmask and four margins, with exclusive
 * zone -1 so the margins count from the output edge, not from the panel's
 * own reserved zone.
 */
final case class PopupPlacement(anchor: Int, top: Int, right: Int, bottom: Int, left: Int)

/**
 * The per-widget detail view (temperature-widget design R3;
 * choice: strut's own overlay layer surface, not an `xdg_popup`, and opened
 * by a click on the widget rather than a compositor keybind): one line per
 * reading in a buffer `N * GlyphHeight + padding` tall, next to the widget
 * on the panel's window-facing side. Read-only.
 */
object DetailPopup:

  val Font: CellFont = Clock.Font
  val Pad: Int       = 8

  private val Background = Colour.argb(0xF01E1E2EL) // the panel's own background
  /** A 1 px frame; off every colour the headless pixel checks count, so the popup check can count it. */
  val Border: Colour     = Colour.argb(0xFFF5C2E7L)
  private val Fg         = Colour.argb(0xFFA6E3A1L) // off the clock's cd d6 f4, which the pixel checks count

  /** Widgets with a detail view: thermal (R3). Others gain one as their detail lines get a design. */
  def opensFor(t: PanelTarget): Boolean = t == PanelTarget.Thermal

  /** R3: every thermal zone, `Policy` last ([[Thermal.detailLines]]); a host with none says so. */
  def thermalLines(rs: List[ThermalReading]): List[String] =
    if rs.isEmpty then List("no thermal zones") else Thermal.detailLines(rs)

  /** The buffer for `lines`: the widest line by `lines.length` rows, plus [[Pad]] all round; never empty. */
  def size(lines: List[String]): Size =
    val cols = math.max(1, lines.map(_.length).maxOption.getOrElse(0))
    Size(cols * Font.w + 2 * Pad, math.max(1, lines.length) * Font.h + 2 * Pad)

  def draws(lines: List[String]): Vector[Draw] =
    val sz = size(lines)
    Vector(
      Draw.Rect(0, 0, sz.w, sz.h, Border),
      Draw.Rect(1, 1, sz.w - 2, sz.h - 2, Background)
    ) ++ lines.zipWithIndex.map((l, i) => Draw.Text(Pad, Pad + i * Font.h, l, Style(Fg)))

  /**
   * The popup beside `slot` (the clicked target's rectangle in the panel
   * buffer `buf`), on the window-facing side of an `edge` panel: one panel
   * thickness in from the edge, aligned with the slot's start along the
   * panel and pulled back so it never runs past the panel's far end.
   */
  def place(edge: Edge, buf: Size, slot: Rect, popup: Size): PopupPlacement =
    def along(start: Int, length: Int, extent: Int): Int =
      math.max(0, math.min(start, length - extent))
    edge match
      case Edge.Top =>
        PopupPlacement(Panel.AnchorTop | Panel.AnchorLeft, buf.h, 0, 0, along(slot.x, buf.w, popup.w))
      case Edge.Bottom =>
        PopupPlacement(Panel.AnchorBottom | Panel.AnchorLeft, 0, 0, buf.h, along(slot.x, buf.w, popup.w))
      case Edge.Left =>
        PopupPlacement(Panel.AnchorLeft | Panel.AnchorTop, along(slot.y, buf.h, popup.h), 0, 0, buf.w)
      case Edge.Right =>
        PopupPlacement(Panel.AnchorRight | Panel.AnchorTop, along(slot.y, buf.h, popup.h), buf.w, 0, 0)
