package core.panel

import core.geometry.Rect

/** Why the panel is currently revealed. */
enum RevealCause:
  case Hover, Toggle

/** Auto-hide visibility state. Pure — no FFI, no timers, no pointer position. */
enum PanelVisibility:
  case Hidden
  case Revealed(by: RevealCause)
  case Pinned

/** Pointer, timer and keybinding inputs the state machine reacts to. */
enum VisibilityEvent:
  case Enter, Leave, GraceElapsed, Toggle, Pin

/** What the shell should do with the grace `timerfd` after a transition. */
enum GraceTimer:
  case Keep, Arm, Disarm

/** A transition's result: the next state, and the timer effect to apply. */
final case class Step(next: PanelVisibility, timer: GraceTimer)

/**
 * Pure auto-hide state machine.
 *
 * The grace timer is an effect the shell owns (a `timerfd`), not part of the
 * state — `step` only says whether to arm, disarm, or leave it as is. This
 * keeps `PanelVisibility` exactly the three cases design §9 names, with no
 * `pointerInside` field folded in.
 */
object PanelVisibility:

  import VisibilityEvent.*

  /** `autohide: false` is today's behaviour — always pinned. */
  def initial(autohide: Boolean): PanelVisibility =
    if autohide then PanelVisibility.Hidden else PanelVisibility.Pinned

  def step(v: PanelVisibility, e: VisibilityEvent): Step = (v, e) match
    case (PanelVisibility.Hidden, Enter)        => Step(PanelVisibility.Revealed(RevealCause.Hover), GraceTimer.Disarm)
    case (PanelVisibility.Hidden, Leave)        => Step(PanelVisibility.Hidden, GraceTimer.Keep)
    case (PanelVisibility.Hidden, GraceElapsed) => Step(PanelVisibility.Hidden, GraceTimer.Keep)
    case (PanelVisibility.Hidden, Toggle)       => Step(PanelVisibility.Revealed(RevealCause.Toggle), GraceTimer.Disarm)
    case (PanelVisibility.Hidden, Pin)          => Step(PanelVisibility.Pinned, GraceTimer.Disarm)

    case (PanelVisibility.Revealed(RevealCause.Hover), Enter)        => Step(PanelVisibility.Revealed(RevealCause.Hover), GraceTimer.Disarm)
    case (PanelVisibility.Revealed(RevealCause.Hover), Leave)        => Step(PanelVisibility.Revealed(RevealCause.Hover), GraceTimer.Arm)
    case (PanelVisibility.Revealed(RevealCause.Hover), GraceElapsed) => Step(PanelVisibility.Hidden, GraceTimer.Keep)
    case (PanelVisibility.Revealed(RevealCause.Hover), Toggle)       => Step(PanelVisibility.Pinned, GraceTimer.Disarm)
    case (PanelVisibility.Revealed(RevealCause.Hover), Pin)          => Step(PanelVisibility.Pinned, GraceTimer.Disarm)

    case (PanelVisibility.Revealed(RevealCause.Toggle), Enter)        => Step(PanelVisibility.Revealed(RevealCause.Toggle), GraceTimer.Keep)
    case (PanelVisibility.Revealed(RevealCause.Toggle), Leave)        => Step(PanelVisibility.Revealed(RevealCause.Toggle), GraceTimer.Keep)
    case (PanelVisibility.Revealed(RevealCause.Toggle), GraceElapsed) => Step(PanelVisibility.Revealed(RevealCause.Toggle), GraceTimer.Keep)
    case (PanelVisibility.Revealed(RevealCause.Toggle), Toggle)       => Step(PanelVisibility.Hidden, GraceTimer.Disarm)
    case (PanelVisibility.Revealed(RevealCause.Toggle), Pin)          => Step(PanelVisibility.Pinned, GraceTimer.Disarm)

    case (PanelVisibility.Pinned, Enter)        => Step(PanelVisibility.Pinned, GraceTimer.Keep)
    case (PanelVisibility.Pinned, Leave)        => Step(PanelVisibility.Pinned, GraceTimer.Keep)
    case (PanelVisibility.Pinned, GraceElapsed) => Step(PanelVisibility.Pinned, GraceTimer.Keep)
    case (PanelVisibility.Pinned, Toggle)       => Step(PanelVisibility.Hidden, GraceTimer.Disarm)
    case (PanelVisibility.Pinned, Pin)          => Step(PanelVisibility.Pinned, GraceTimer.Disarm)

  /** `Hidden` requests the sentinel strip; every other state is at full thickness. */
  def requestedThickness(v: PanelVisibility, cfg: PanelConfig, stripPx: Int): Int = v match
    case PanelVisibility.Hidden => stripPx
    case _                      => cfg.thickness

  /** Only `Pinned` reserves space; `Revealed(_)` overlays with zone 0 to avoid retile flicker. */
  def exclusiveZone(v: PanelVisibility, cfg: PanelConfig): Int = v match
    case PanelVisibility.Pinned => Panel.exclusiveZone(cfg)
    case _                      => 0

  /** Only `Pinned` reserves screen space from the output. */
  def reservedRect(v: PanelVisibility, cfg: PanelConfig, output: Rect): Rect = v match
    case PanelVisibility.Pinned => Panel.reservedRect(cfg, output)
    case _                      => Rect(output.x, output.y, 0, 0)
