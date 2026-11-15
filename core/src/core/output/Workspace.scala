package core.output

import core.windows.{WindowId, WindowList, FocusModel}
import core.layout.{LayoutKind, MasterStackConfig}

/**
 * Per-workspace state. Each output has 9 workspaces, each with its own
 * window list, focus model, and tiling configuration.
 *
 * Switching workspaces on an output means switching which Workspace is
 * "active" — the shell hides windows from the old workspace and shows
 * windows from the new one.
 *
 * `minimized` stacks the workspace's minimized windows, most recent first:
 * `Super+Ctrl+N` restores its head.
 *
 * `layout` is the workspace's layout, cycled by
 * `Super+Shift+Space` / `Super+Ctrl+Shift+Space`.
 */
case class Workspace(
  windows:      WindowList,
  focus:        FocusModel,
  tilingConfig: MasterStackConfig,
  minimized:    List[WindowId] = Nil,
  layout:       LayoutKind = LayoutKind.Tile
)

object Workspace:
  val empty: Workspace = Workspace(
    windows      = WindowList.empty,
    focus        = FocusModel.empty,
    tilingConfig = MasterStackConfig.default
  )

  /** Create the default set of 9 empty workspaces. */
  def defaultWorkspaces: Map[WorkspaceId, Workspace] =
    WorkspaceId.all.map(id => id -> empty).toMap
