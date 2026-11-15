package core.layout

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.geometry.Rect
import core.output.{OutputId, OutputInfo}

class PopupPlacementSpec extends ScalaCheckSuite:

  private def output(
    id: String,
    layoutX: Int, layoutY: Int,
    width: Int, height: Int,
    usable: Option[Rect] = None
  ): OutputInfo =
    val base = OutputInfo.create(OutputId(id), width, height, layoutX, layoutY)
    usable.fold(base)(u => base.copy(usableArea = u))

  // ── Translation into toplevel space ─────────────────────────────────

  test("a toplevel at the output origin gets the usable area verbatim") {
    val out = output("HDMI-1", 0, 0, 1920, 1080)
    assertEquals(
      PopupPlacement.unconstrainBox(0, 0, List(out)),
      Some(Rect(0, 0, 1920, 1080))
    )
  }

  test("the box is relative to the toplevel, not the output") {
    val out = output("HDMI-1", 0, 0, 1920, 1080)
    // A toplevel tiled at x=960 sees the screen as starting 960px to its left.
    assertEquals(
      PopupPlacement.unconstrainBox(960, 40, List(out)),
      Some(Rect(-960, -40, 1920, 1080))
    )
  }

  test("an exclusive zone shrinks the box — a menu must not go under a panel") {
    val out = output("HDMI-1", 0, 0, 1920, 1080, usable = Some(Rect(0, 32, 1920, 1048)))
    // Toplevel starts below the panel, so the box starts at its own origin.
    assertEquals(
      PopupPlacement.unconstrainBox(0, 32, List(out)),
      Some(Rect(0, 0, 1920, 1048))
    )
  }

  // ── Output selection ────────────────────────────────────────────────

  test("a toplevel on the second output is constrained by that output") {
    val left  = output("HDMI-1", 0, 0, 1920, 1080)
    val right = output("DP-1", 1920, 0, 2560, 1440)
    assertEquals(
      PopupPlacement.unconstrainBox(2000, 100, List(left, right)),
      Some(Rect(1920 - 2000, -100, 2560, 1440))
    )
  }

  test("output selection does not depend on the order outputs are given") {
    val left  = output("HDMI-1", 0, 0, 1920, 1080)
    val right = output("DP-1", 1920, 0, 2560, 1440)
    assertEquals(
      PopupPlacement.unconstrainBox(2000, 100, List(left, right)),
      PopupPlacement.unconstrainBox(2000, 100, List(right, left))
    )
  }

  test("a toplevel outside every output still gets a box, not None") {
    val out = output("HDMI-1", 0, 0, 1920, 1080)
    assert(PopupPlacement.unconstrainBox(-5000, -5000, List(out)).isDefined)
  }

  test("no outputs means no box") {
    assertEquals(PopupPlacement.unconstrainBox(0, 0, Nil), None)
  }

  // ── Properties ──────────────────────────────────────────────────────

  private val genCoord = Gen.choose(-3000, 3000)

  property("the box always has the usable area's dimensions") {
    forAll(genCoord, genCoord) { (tx: Int, ty: Int) =>
      val out = output("HDMI-1", 0, 0, 1920, 1080, usable = Some(Rect(10, 32, 1900, 1048)))
      PopupPlacement.unconstrainBox(tx, ty, List(out)) match
        case Some(box) => box.w == 1900 && box.h == 1048
        case None      => false
    }
  }

  property("translating to toplevel space and back recovers the usable area") {
    forAll(genCoord, genCoord) { (tx: Int, ty: Int) =>
      val usable = Rect(10, 32, 1900, 1048)
      val out    = output("HDMI-1", 0, 0, 1920, 1080, usable = Some(usable))
      PopupPlacement.unconstrainBox(tx, ty, List(out)) match
        case Some(box) => box.x + tx == usable.x && box.y + ty == usable.y
        case None      => false
    }
  }
