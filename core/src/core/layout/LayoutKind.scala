package core.layout

/**
 * The layout of one workspace (awesome `awful.layout.layouts`).
 * `Tile` is the master-stack layout; `TileLeft`, `TileBottom`, `TileTop` are
 * its awesome variants, named after the side the stack goes to.
 * `Fair` / `FairHorizontal` are awesome's `fair` / `fair.horizontal`, a grid
 * of equal cells.
 * `Max` gives every tiled window the whole usable area (the focused one on
 * top), `Floating` leaves geometry to the windows. `name` is the IPC spelling
 * (awesome's layout names).
 */
enum LayoutKind(val name: String):
  case Tile       extends LayoutKind("tile")
  case TileLeft   extends LayoutKind("tileleft")
  case TileBottom extends LayoutKind("tilebottom")
  case TileTop    extends LayoutKind("tiletop")
  case Fair           extends LayoutKind("fairv")
  case FairHorizontal extends LayoutKind("fairh")
  case Max        extends LayoutKind("max")
  case Floating   extends LayoutKind("floating")

  /** `delta` steps along the cycle, wrapping (awesome `awful.layout.inc`). */
  def cycle(delta: Int): LayoutKind =
    LayoutKind.fromOrdinal(Math.floorMod(ordinal + delta, LayoutKind.values.length))

  /** The master width/count chords act only in tile layouts. */
  def isTile: Boolean = this match
    case LayoutKind.Tile | LayoutKind.TileLeft | LayoutKind.TileBottom | LayoutKind.TileTop => true
    case LayoutKind.Fair | LayoutKind.FairHorizontal | LayoutKind.Max | LayoutKind.Floating => false
