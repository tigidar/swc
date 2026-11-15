package core.output

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.geometry.{Point, Rect}

class BackgroundSpec extends ScalaCheckSuite:

  private def out(name: String, x: Int, y: Int, w: Int, h: Int): OutputInfo =
    OutputInfo.create(OutputId(name), w, h, x, y)

  test("no outputs: empty rect") {
    assertEquals(Background.layoutBounds(Nil), Rect(0, 0, 0, 0))
  }

  test("beast's layout — eDP-1 at 6000..9840 is inside the background") {
    val outputs = List(
      out("DVI-I-1", 0, 0, 1920, 1080),
      out("HDMI-A-1", 1920, 0, 2560, 1440),
      out("DP-1", 4480, 0, 1520, 1080),
      out("eDP-1", 6000, 0, 3840, 2160)
    )
    assertEquals(Background.layoutBounds(outputs), Rect(0, 0, 9840, 2160))
  }

  test("negative positions: the box starts at the leftmost / topmost output") {
    val outputs = List(out("A", 0, 0, 1920, 1080), out("B", -1080, -240, 1080, 1920))
    assertEquals(Background.layoutBounds(outputs), Rect(-1080, -240, 3000, 1920))
  }

  private val genOutput: Gen[OutputInfo] =
    for
      x <- Gen.choose(-20000, 20000)
      y <- Gen.choose(-20000, 20000)
      w <- Gen.choose(1, 8000)
      h <- Gen.choose(1, 8000)
    yield out(s"O$x$y", x, y, w, h)

  property("every output's four corners lie inside the background") {
    forAll(Gen.nonEmptyListOf(genOutput)) { outputs =>
      val bg = Background.layoutBounds(outputs)
      outputs.forall { o =>
        List(
          Point(o.layoutX, o.layoutY),
          Point(o.layoutX + o.width - 1, o.layoutY),
          Point(o.layoutX, o.layoutY + o.height - 1),
          Point(o.layoutX + o.width - 1, o.layoutY + o.height - 1)
        ).forall(bg.contains)
      }
    }
  }
