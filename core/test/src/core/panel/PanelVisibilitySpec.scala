package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.{Arbitrary, Gen}
import core.geometry.Rect

class PanelVisibilitySpec extends ScalaCheckSuite:

  // ── Arbitrary instances ─────────────────────────────────────────────

  given Arbitrary[RevealCause] = Arbitrary(Gen.oneOf(RevealCause.values.toSeq))

  given Arbitrary[PanelVisibility] = Arbitrary(
    Gen.oneOf(
      Gen.const(PanelVisibility.Hidden),
      Arbitrary.arbitrary[RevealCause].map(PanelVisibility.Revealed.apply),
      Gen.const(PanelVisibility.Pinned)
    )
  )

  given Arbitrary[VisibilityEvent] = Arbitrary(Gen.oneOf(VisibilityEvent.values.toSeq))

  given Arbitrary[Edge] = Arbitrary(Gen.oneOf(Edge.values.toSeq))

  given Arbitrary[PanelLayer] = Arbitrary(Gen.oneOf(PanelLayer.values.toSeq))

  given Arbitrary[PanelConfig] = Arbitrary(
    for
      edge <- Arbitrary.arbitrary[Edge]
      t    <- Gen.choose(1, 100)
      l    <- Arbitrary.arbitrary[PanelLayer]
      excl <- Gen.oneOf(true, false)
    yield PanelConfig(edge, t, l, excl)
  )

  /** Outputs large enough that a panel always fits. */
  given Arbitrary[Rect] = Arbitrary(
    for
      x <- Gen.choose(-2000, 2000)
      y <- Gen.choose(-2000, 2000)
      w <- Gen.choose(200, 3840)
      h <- Gen.choose(200, 2160)
    yield Rect(x, y, w, h)
  )

  // ── Totality ────────────────────────────────────────────────────────

  property("step is total — no exception for any state x event"):
    forAll: (v: PanelVisibility, e: VisibilityEvent) =>
      PanelVisibility.step(v, e)
      true

  // ── Reserved rect ───────────────────────────────────────────────────

  property("Pinned reserves exactly Panel.reservedRect; every other state reserves nothing"):
    forAll: (v: PanelVisibility, cfg: PanelConfig, out: Rect) =>
      val r = PanelVisibility.reservedRect(v, cfg, out)
      v match
        case PanelVisibility.Pinned => r == Panel.reservedRect(cfg, out)
        case _                      => r.w == 0 && r.h == 0

  // ── Exclusive zone ──────────────────────────────────────────────────

  property("exclusive zone is Panel.exclusiveZone for Pinned, 0 otherwise"):
    forAll: (v: PanelVisibility, cfg: PanelConfig) =>
      val z = PanelVisibility.exclusiveZone(v, cfg)
      v match
        case PanelVisibility.Pinned => z == Panel.exclusiveZone(cfg)
        case _                      => z == 0

  test("a non-exclusive Pinned panel still requests zero zone (--no-exclusive stays zero even pinned)"):
    val cfg = PanelConfig(Edge.Top, 32, exclusive = false)
    assertEquals(PanelVisibility.exclusiveZone(PanelVisibility.Pinned, cfg), 0)

  // ── Requested thickness ─────────────────────────────────────────────

  property("requested thickness is stripPx for Hidden, cfg.thickness otherwise"):
    forAll(Arbitrary.arbitrary[PanelVisibility], Arbitrary.arbitrary[PanelConfig], Gen.choose(1, 10)):
      (v: PanelVisibility, cfg: PanelConfig, stripPx: Int) =>
        val t = PanelVisibility.requestedThickness(v, cfg, stripPx)
        v match
          case PanelVisibility.Hidden => t == stripPx
          case _                      => t == cfg.thickness

  // ── Transition table — the load-bearing cases ────────────────────────

  test("toggle from Revealed(Hover) pins the panel"):
    val s = PanelVisibility.step(PanelVisibility.Revealed(RevealCause.Hover), VisibilityEvent.Toggle)
    assertEquals(s, Step(PanelVisibility.Pinned, GraceTimer.Disarm))

  test("toggle from Pinned hides the panel"):
    val s = PanelVisibility.step(PanelVisibility.Pinned, VisibilityEvent.Toggle)
    assertEquals(s, Step(PanelVisibility.Hidden, GraceTimer.Disarm))

  test("toggle twice from Hidden returns to Hidden"):
    val once  = PanelVisibility.step(PanelVisibility.Hidden, VisibilityEvent.Toggle)
    val twice = PanelVisibility.step(once.next, VisibilityEvent.Toggle)
    assertEquals(twice.next, PanelVisibility.Hidden)

  property("Enter never yields Hidden"):
    forAll: (v: PanelVisibility) =>
      PanelVisibility.step(v, VisibilityEvent.Enter).next != PanelVisibility.Hidden

  property("GraceElapsed changes state only from Revealed(Hover)"):
    forAll: (v: PanelVisibility) =>
      val next = PanelVisibility.step(v, VisibilityEvent.GraceElapsed).next
      v match
        case PanelVisibility.Revealed(RevealCause.Hover) => next == PanelVisibility.Hidden
        case other                                       => next == other

  property("Pin is idempotent"):
    forAll: (v: PanelVisibility) =>
      val once  = PanelVisibility.step(v, VisibilityEvent.Pin)
      val twice = PanelVisibility.step(once.next, VisibilityEvent.Pin)
      once.next == PanelVisibility.Pinned && twice == Step(PanelVisibility.Pinned, GraceTimer.Disarm)

  // ── Initial state ───────────────────────────────────────────────────

  test("initial(false) is Pinned (today's behaviour)"):
    assertEquals(PanelVisibility.initial(false), PanelVisibility.Pinned)

  test("initial(true) is Hidden"):
    assertEquals(PanelVisibility.initial(true), PanelVisibility.Hidden)
