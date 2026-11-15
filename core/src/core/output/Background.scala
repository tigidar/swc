package core.output

import core.geometry.Rect

/**
 * The background rect behind every output.
 *
 * The shell sizes one `wlr_scene_rect` to the layout's bounding box, so every
 * output shows the background wherever no window or layer surface covers it,
 * however far right or down the layout reaches.
 */
object Background:

  /** Smallest rect enclosing every output's layout box; empty when there are no outputs. */
  def layoutBounds(outputs: Iterable[OutputInfo]): Rect =
    outputs.foldLeft(Rect(0, 0, 0, 0)) { (acc, o) =>
      acc.union(Rect(o.layoutX, o.layoutY, o.width, o.height))
    }
