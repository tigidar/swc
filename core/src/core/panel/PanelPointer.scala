package core.panel

import core.geometry.{Point, Rect}

/** Which of strut's surfaces a pointer event is on. */
enum PointerSurface:
  case Panel, Detail
  /** The configuration popup. */
  case Config

/**
 * `wl_pointer` events as the C shim queues them, coordinates
 * already truncated from `wl_fixed` to surface-local pixels. Motion and
 * button carry no surface: they belong to the one last entered.
 */
enum PointerEvent:
  case Enter(surface: PointerSurface, x: Int, y: Int)
  case Leave
  case Motion(x: Int, y: Int)
  case Button(button: Int, pressed: Boolean)

/** The surface the pointer is over (`None` = none of strut's) and where on it. */
final case class PointerState(surface: Option[PointerSurface], pos: Point)

object PointerState:
  val Outside: PointerState = PointerState(None, Point(0, 0))

/** What a click asks the shell to do. */
enum PanelAction:
  /** swc's `switch-workspace` — the `Control` tier, never `Privileged` (ipc-authorization §5). */
  case SwitchWorkspace(n: Int)
  case ToggleDetail(target: PanelTarget)
  case CloseDetail
  /** The gear opens or closes the configuration popup. */
  case ToggleConfig
  /** A press on the configuration popup at popup-local `p` ([[ConfigPopup.click]]). */
  case ConfigClick(p: Point)

/**
 * The pointer as a pure state machine over [[PointerEvent]]s: where it is,
 * which [[PanelTarget]] it hovers, what a click does. The shell drains the
 * C queue, folds each event through [[step]] and acts on [[click]].
 */
object PanelPointer:

  /** `BTN_LEFT` from linux/input-event-codes.h — the only button that clicks. */
  val BtnLeft = 0x110

  def step(s: PointerState, ev: PointerEvent): PointerState = ev match
    case PointerEvent.Enter(surface, x, y) => PointerState(Some(surface), Point(x, y))
    case PointerEvent.Leave                => PointerState.Outside
    case PointerEvent.Motion(x, y)         => s.copy(pos = Point(x, y))
    case _: PointerEvent.Button            => s

  /** The panel target under the pointer; `None` off the panel (over a popup, or outside). */
  def hover(s: PointerState, targets: Vector[(PanelTarget, Rect)]): Option[PanelTarget] =
    if s.surface.contains(PointerSurface.Panel) then PanelView.hit(targets, s.pos) else None

  /**
   * The action of `ev` in state `s` (the state before the event — a button
   * does not move the pointer). A left press on a workspace cell switches to
   * it; on a widget with a detail view toggles that view; anywhere on the
   * detail popup closes it; the gear toggles the configuration popup and a
   * press on that popup is its own click. Everything else — releases, other buttons, a press off
   * every target — does nothing.
   */
  def click(s: PointerState, targets: Vector[(PanelTarget, Rect)], ev: PointerEvent): Option[PanelAction] =
    ev match
      case PointerEvent.Button(BtnLeft, true) =>
        s.surface match
          case Some(PointerSurface.Detail) => Some(PanelAction.CloseDetail)
          case Some(PointerSurface.Config) => Some(PanelAction.ConfigClick(s.pos))
          case Some(PointerSurface.Panel) =>
            PanelView.hit(targets, s.pos).flatMap {
              case PanelTarget.Workspace(n)        => Some(PanelAction.SwitchWorkspace(n))
              case PanelTarget.Gear                => Some(PanelAction.ToggleConfig)
              case t if DetailPopup.opensFor(t)    => Some(PanelAction.ToggleDetail(t))
              case _                               => None
            }
          case None => None
      case _ => None
