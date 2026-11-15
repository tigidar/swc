package core.output

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen
import kyo.*
import core.state.*

/**
 * [[OutputOrder.spatial]] sorts outputs by `(layoutX, layoutY,
 * name)`, so the order does not depend on the hotplug order kept in
 * `CompositorState.outputOrder`.
 */
class OutputOrderSpec extends ScalaCheckSuite:

  private val cfg = CompositorConfig.default

  /** Hotplug `outs` (name, x, y) in the given order. */
  private def plug(outs: List[(String, Int, Int)]): CompositorState =
    outs.foldLeft(CompositorState.empty) { case (s, (n, x, y)) =>
      EventHandler.run(cfg, s)(OutputHandler.addOutput(OutputId(n), 1920, 1080, x, y))._1
    }

  private def spatial(s: CompositorState) = OutputOrder.spatial(s.outputs.values).map(OutputId.value)

  test("left to right, then top to bottom, name breaks ties") {
    val s = plug(List(("DP-2", 1920, 0), ("eDP-1", 0, 1080), ("HDMI-A-1", 0, 0), ("DP-1", 1920, 0), ("DP-3", 3840, 0)))
    assertEquals(spatial(s), List("HDMI-A-1", "eDP-1", "DP-1", "DP-2", "DP-3"))
  }

  test("empty") {
    assertEquals(OutputOrder.spatial(Nil), Nil)
  }

  private val genOutputs: Gen[List[(String, Int, Int)]] =
    for
      n   <- Gen.choose(1, 6)
      pos <- Gen.listOfN(n, Gen.zip(Gen.choose(0, 3).map(_ * 1920), Gen.choose(0, 1).map(_ * 1080)))
    yield pos.zipWithIndex.map { case ((x, y), i) => (s"OUT-$i", x, y) }

  property("same outputs in any hotplug order give the same spatial order") {
    forAll(genOutputs, Gen.long) { (outs, seed) =>
      val shuffled = new scala.util.Random(seed).shuffle(outs)
      assertEquals(spatial(plug(shuffled)), spatial(plug(outs)))
      assertEquals(spatial(plug(outs)), outs.sortBy(o => (o._2, o._3, o._1)).map(_._1))
    }
  }
