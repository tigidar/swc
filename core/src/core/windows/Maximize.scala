package core.windows

import core.geometry.Rect

/**
 * Maximize mode of a window (awesome `c.maximized`, `c.maximized_vertical`,
 * `c.maximized_horizontal`).
 */
enum Maximize:
  case Both, Vertical, Horizontal

  /**
   * The rectangle a window with geometry `base` takes when maximized in this
   * mode: the usable area on the maximized axis, `base` on the other.
   */
  def fill(base: Rect, usable: Rect): Rect = this match
    case Both       => usable
    case Vertical   => Rect(base.x, usable.y, base.w, usable.h)
    case Horizontal => Rect(usable.x, base.y, usable.w, base.h)
