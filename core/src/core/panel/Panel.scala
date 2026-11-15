package core.panel

import core.geometry.{Rect, Size}

/** Which screen edge the panel docks to. */
enum Edge:
  case Top, Bottom, Left, Right

  /** Top/Bottom panels run along the X axis; Left/Right along Y. */
  def isHorizontal: Boolean = this match
    case Top | Bottom => true
    case Left | Right => false

object Edge:
  /** CLI flag and config-file spelling; one list, shared both ways. */
  private val names = Map(Top -> "top", Bottom -> "bottom", Left -> "left", Right -> "right")

  def parse(s: String): Option[Edge] = names.find(_._2 == s).map(_._1)

  def name(e: Edge): String = names(e)

/** zwlr_layer_shell_v1 layer. Wire values are protocol constants. */
enum PanelLayer(val wire: Int):
  case Background extends PanelLayer(0)
  case Bottom     extends PanelLayer(1)
  case Top        extends PanelLayer(2)
  case Overlay    extends PanelLayer(3)

object PanelLayer:
  /** CLI flag and config-file spelling; one list, shared both ways. */
  private val names =
    Map(Background -> "background", Bottom -> "bottom", Top -> "top", Overlay -> "overlay")

  def parse(s: String): Option[PanelLayer] = names.find(_._2 == s).map(_._1)

  def name(l: PanelLayer): String = names(l)

/** Where widgets sit along the panel's long axis; the model lives in `core.widget`. */
type Align = core.widget.Align
val Align: core.widget.Align.type = core.widget.Align

/**
 * Panel placement configuration.
 *
 * @param thickness height for Top/Bottom, width for Left/Right
 * @param exclusive reserve space so tiled windows don't overlap the panel
 */
final case class PanelConfig(
  edge:      Edge,
  thickness: Int,
  layer:     PanelLayer = PanelLayer.Top,
  exclusive: Boolean    = true
)

/**
 * Pure layer-shell placement arithmetic.
 *
 * This is the panel's entire contract with the compositor: which anchor
 * bitmask to send, what size to request, and how much space to reserve.
 * Everything here is total and JVM-testable — no Wayland, no FFI.
 */
object Panel:

  // zwlr_layer_surface_v1_anchor bits (protocol constants).
  val AnchorTop    = 1
  val AnchorBottom = 2
  val AnchorLeft   = 4
  val AnchorRight  = 8

  /**
   * Anchor bitmask for an edge.
   *
   * A bar anchors to its own edge *and* to both perpendicular edges — that is
   * what makes it span the full length of the output. Anchoring only to the
   * single edge would leave the compositor free to pick any width.
   */
  def anchorMask(edge: Edge): Int = edge match
    case Edge.Top    => AnchorTop    | AnchorLeft | AnchorRight
    case Edge.Bottom => AnchorBottom | AnchorLeft | AnchorRight
    case Edge.Left   => AnchorLeft   | AnchorTop  | AnchorBottom
    case Edge.Right  => AnchorRight  | AnchorTop  | AnchorBottom

  /**
   * Size to request from the compositor.
   *
   * `0` in the long axis means "you decide" — with both perpendicular anchors
   * set, the compositor fills the output and reports the real value back in
   * the configure event. Only the thickness is ours to choose.
   */
  def requestedSize(cfg: PanelConfig): Size =
    if cfg.edge.isHorizontal then Size(0, cfg.thickness)
    else Size(cfg.thickness, 0)

  /**
   * Exclusive zone: how much space to reserve along the anchored edge.
   * `0` means "float over windows without reserving".
   */
  def exclusiveZone(cfg: PanelConfig): Int =
    if cfg.exclusive then cfg.thickness else 0

  /**
   * The buffer to allocate once the compositor has configured the surface.
   *
   * The configure carries the resolved long-axis extent; the thickness stays
   * ours. A compositor may legitimately send 0 for a dimension it wants us to
   * choose, so fall back to the requested thickness rather than allocating an
   * empty buffer.
   */
  def bufferSize(cfg: PanelConfig, configured: Size): Size =
    if cfg.edge.isHorizontal then
      Size(configured.w, if configured.h > 0 then configured.h else cfg.thickness)
    else
      Size(if configured.w > 0 then configured.w else cfg.thickness, configured.h)

  /**
   * The screen region this panel reserves, given the output rectangle.
   *
   * Used to predict the usable area a compositor will be left with — the
   * property worth testing, since it is the panel's whole effect on tiling.
   */
  def reservedRect(cfg: PanelConfig, output: Rect): Rect =
    if !cfg.exclusive then Rect(output.x, output.y, 0, 0)
    else
      val t = cfg.thickness
      cfg.edge match
        case Edge.Top    => Rect(output.x, output.y, output.w, t)
        case Edge.Bottom => Rect(output.x, output.y + output.h - t, output.w, t)
        case Edge.Left   => Rect(output.x, output.y, t, output.h)
        case Edge.Right  => Rect(output.x + output.w - t, output.y, t, output.h)

  /** The area left for tiled windows after this panel takes its zone. */
  def usableArea(cfg: PanelConfig, output: Rect): Rect =
    if !cfg.exclusive then output
    else
      val t = cfg.thickness.min(if cfg.edge.isHorizontal then output.h else output.w)
      cfg.edge match
        case Edge.Top    => Rect(output.x, output.y + t, output.w, output.h - t)
        case Edge.Bottom => Rect(output.x, output.y, output.w, output.h - t)
        case Edge.Left   => Rect(output.x + t, output.y, output.w - t, output.h)
        case Edge.Right  => Rect(output.x, output.y, output.w - t, output.h)
