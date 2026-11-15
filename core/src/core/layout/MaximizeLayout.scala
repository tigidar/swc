package core.layout

import core.geometry.Rect
import core.windows.{WindowId, WindowList}

/**
 * Placement of maximized windows. A shown, maximized, not
 * fullscreen window fills `usable` (the output's area minus layer-shell
 * struts) on its maximized axis. On the other axis it keeps its base
 * geometry: the tile it would have without the maximize when tiled, the
 * shell-recorded pre-maximize geometry in `floatBase` when floating
 * (`usable` when none is recorded). The shell raises these above the tiles.
 * The tile comes from the workspace's `layout`; under `Floating`
 * a tiled window has no tile, so its recorded geometry is the base too.
 */
object MaximizeLayout:

  def arrange(
    config:    MasterStackConfig,
    windows:   WindowList,
    usable:    Rect,
    floatBase: Map[WindowId, Rect],
    layout:    LayoutKind = LayoutKind.Tile
  ): Map[WindowId, Rect] =
    windows.ordered.flatMap { id =>
      windows.get(id).filter(w => w.shown && !w.fullscreen).flatMap { w =>
        w.maximized.map { mode =>
          val base =
            if w.floating || layout == LayoutKind.Floating then floatBase.getOrElse(id, usable)
            else WorkspaceLayout.arrange(layout, config, windows.add(w.copy(maximized = None)), usable)
              .getOrElse(id, usable)
          id -> mode.fill(base, usable)
        }
      }
    }.toMap
