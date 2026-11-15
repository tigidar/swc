package core.layout

import core.geometry.{Point, Rect}
import core.output.{OutputId, OutputInfo}

/**
 * Where a popup is allowed to go.
 *
 * A client positions a popup in coordinates relative to its parent surface and
 * has no idea where that surface sits on screen, so keeping a menu on-screen is
 * the compositor's job: it hands wlroots a box the popup must fit inside and
 * wlroots slides/flips the popup according to the client's positioner rules
 * (`wlr_xdg_popup_unconstrain_from_box`).
 *
 * That box must be expressed in the popup's **root toplevel surface** coordinate
 * space — hence the translation here — and it is the output's *usable area*, not
 * its full rectangle, so a menu is not drawn under a layer-shell panel that has
 * claimed an exclusive zone.
 */
object PopupPlacement:

  /**
   * The box a popup anchored to a toplevel at `(toplevelX, toplevelY)` (layout
   * coordinates) must be unconstrained within, in that toplevel's surface
   * coordinate space.
   *
   * `None` only when there are no outputs at all — with an output present it is
   * always better to constrain against a plausible one than to leave the popup
   * wherever the client asked, which is how menus end up off-screen.
   */
  def unconstrainBox(
    toplevelX: Int,
    toplevelY: Int,
    outputs: Iterable[OutputInfo]
  ): Option[Rect] =
    outputFor(toplevelX, toplevelY, outputs).map { out =>
      val area = out.usableArea
      Rect(area.x - toplevelX, area.y - toplevelY, area.w, area.h)
    }

  /**
   * The output containing the point, else the first in layout order. The
   * fallback matters: a toplevel can briefly sit outside every output (mid
   * hot-plug, or before its first layout pass), and a popup opened right then
   * should still be constrained somewhere rather than not at all.
   */
  private def outputFor(x: Int, y: Int, outputs: Iterable[OutputInfo]): Option[OutputInfo] =
    val ordered = outputs.toList.sortBy(o => (o.layoutX, o.layoutY, OutputId.value(o.id)))
    val point   = Point(x, y)
    ordered
      .find(o => Rect(o.layoutX, o.layoutY, o.width, o.height).contains(point))
      .orElse(ordered.headOption)
