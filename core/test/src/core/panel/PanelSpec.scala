package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.{Arbitrary, Gen}
import core.geometry.Rect

class PanelSpec extends ScalaCheckSuite:

  // ── Arbitrary instances ─────────────────────────────────────────────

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

  // ── Anchoring ───────────────────────────────────────────────────────

  test("anchor mask pins the panel's own edge"):
    assertEquals(Panel.anchorMask(Edge.Top)    & Panel.AnchorTop,    Panel.AnchorTop)
    assertEquals(Panel.anchorMask(Edge.Bottom) & Panel.AnchorBottom, Panel.AnchorBottom)
    assertEquals(Panel.anchorMask(Edge.Left)   & Panel.AnchorLeft,   Panel.AnchorLeft)
    assertEquals(Panel.anchorMask(Edge.Right)  & Panel.AnchorRight,  Panel.AnchorRight)

  property("anchor mask always pins exactly three edges — own plus both perpendicular"):
    forAll: (edge: Edge) =>
      val m = Panel.anchorMask(edge)
      Integer.bitCount(m) == 3

  test("a horizontal panel is not anchored to the opposite edge"):
    assertEquals(Panel.anchorMask(Edge.Top) & Panel.AnchorBottom, 0)
    assertEquals(Panel.anchorMask(Edge.Bottom) & Panel.AnchorTop, 0)
    assertEquals(Panel.anchorMask(Edge.Left) & Panel.AnchorRight, 0)
    assertEquals(Panel.anchorMask(Edge.Right) & Panel.AnchorLeft, 0)

  // ── Requested size ──────────────────────────────────────────────────

  property("requested size is zero on the long axis and thickness on the short one"):
    forAll: (cfg: PanelConfig) =>
      val s = Panel.requestedSize(cfg)
      if cfg.edge.isHorizontal then s.w == 0 && s.h == cfg.thickness
      else s.h == 0 && s.w == cfg.thickness

  // ── Exclusive zone ──────────────────────────────────────────────────

  property("exclusive zone is the thickness when reserving, else zero"):
    forAll: (cfg: PanelConfig) =>
      Panel.exclusiveZone(cfg) == (if cfg.exclusive then cfg.thickness else 0)

  // ── Buffer sizing ───────────────────────────────────────────────────

  /** A realistic long-axis extent as a compositor would report it. */
  private val longAxis: Gen[Int] = Gen.choose(1, 7680)

  property("a fully-specified configure is taken verbatim"):
    forAll(Arbitrary.arbitrary[PanelConfig], longAxis, Gen.choose(1, 200)):
      (cfg: PanelConfig, l: Int, t: Int) =>
        val configured =
          if cfg.edge.isHorizontal then core.geometry.Size(l, t)
          else core.geometry.Size(t, l)
        Panel.bufferSize(cfg, configured) == configured

  property("a zero long axis is honoured, but a zero thickness falls back to ours"):
    forAll(Arbitrary.arbitrary[PanelConfig], longAxis):
      (cfg: PanelConfig, l: Int) =>
        val configured =
          if cfg.edge.isHorizontal then core.geometry.Size(l, 0)
          else core.geometry.Size(0, l)
        val b = Panel.bufferSize(cfg, configured)
        val (long, thick) =
          if cfg.edge.isHorizontal then (b.w, b.h) else (b.h, b.w)
        long == l && thick == cfg.thickness

  test("a zero dimension in the configure falls back to the requested thickness"):
    val top = PanelConfig(Edge.Top, 32)
    assertEquals(Panel.bufferSize(top, core.geometry.Size(1920, 0)).h, 32)
    val left = PanelConfig(Edge.Left, 48)
    assertEquals(Panel.bufferSize(left, core.geometry.Size(0, 1080)).w, 48)

  property("buffer is never empty when the compositor reports a real long axis"):
    forAll(Arbitrary.arbitrary[PanelConfig], longAxis):
      (cfg: PanelConfig, l: Int) =>
        val configured =
          if cfg.edge.isHorizontal then core.geometry.Size(l, 0)
          else core.geometry.Size(0, l)
        val b = Panel.bufferSize(cfg, configured)
        b.w > 0 && b.h > 0

  // ── The load-bearing property ───────────────────────────────────────

  property("reserved region and usable area exactly partition the output"):
    forAll: (cfg: PanelConfig, out: Rect) =>
      val reserved = Panel.reservedRect(cfg, out)
      val usable   = Panel.usableArea(cfg, out)
      if !cfg.exclusive then usable == out
      else
        val reservedArea = reserved.w.toLong * reserved.h.toLong
        val usableArea   = usable.w.toLong * usable.h.toLong
        val outputArea   = out.w.toLong * out.h.toLong
        reservedArea + usableArea == outputArea

  property("reserved region never escapes the output"):
    forAll: (cfg: PanelConfig, out: Rect) =>
      val r = Panel.reservedRect(cfg, out)
      r.x >= out.x && r.y >= out.y &&
      r.x + r.w <= out.x + out.w && r.y + r.h <= out.y + out.h

  property("usable area never escapes the output"):
    forAll: (cfg: PanelConfig, out: Rect) =>
      val u = Panel.usableArea(cfg, out)
      u.x >= out.x && u.y >= out.y &&
      u.x + u.w <= out.x + out.w && u.y + u.h <= out.y + out.h

  property("reserved region and usable area do not overlap"):
    forAll: (cfg: PanelConfig, out: Rect) =>
      val r = Panel.reservedRect(cfg, out)
      val u = Panel.usableArea(cfg, out)
      r.intersect(u).forall(_.isEmpty)

  property("a non-exclusive panel reserves nothing and costs no space"):
    forAll: (cfg: PanelConfig, out: Rect) =>
      val floating = cfg.copy(exclusive = false)
      Panel.reservedRect(floating, out).isEmpty &&
      Panel.usableArea(floating, out) == out

  test("a top panel pushes the usable area down, not up"):
    val out = Rect(0, 0, 1920, 1080)
    val u   = Panel.usableArea(PanelConfig(Edge.Top, 32), out)
    assertEquals(u, Rect(0, 32, 1920, 1048))

  test("a bottom panel shortens the usable area without moving its origin"):
    val out = Rect(0, 0, 1920, 1080)
    val u   = Panel.usableArea(PanelConfig(Edge.Bottom, 32), out)
    assertEquals(u, Rect(0, 0, 1920, 1048))

  test("a left panel moves the usable origin right"):
    val out = Rect(0, 0, 1920, 1080)
    val u   = Panel.usableArea(PanelConfig(Edge.Left, 48), out)
    assertEquals(u, Rect(48, 0, 1872, 1080))

  test("a right panel narrows without moving its origin"):
    val out = Rect(0, 0, 1920, 1080)
    val u   = Panel.usableArea(PanelConfig(Edge.Right, 48), out)
    assertEquals(u, Rect(0, 0, 1872, 1080))

  test("panel geometry respects a non-zero output origin (multi-monitor)"):
    val out = Rect(1920, 0, 2560, 1440)
    assertEquals(Panel.usableArea(PanelConfig(Edge.Top, 40), out), Rect(1920, 40, 2560, 1400))
    assertEquals(Panel.reservedRect(PanelConfig(Edge.Top, 40), out), Rect(1920, 0, 2560, 40))
