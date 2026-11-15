package core.widget

import munit.FunSuite
import pixfont.Blit.Clip
import core.panel.Clock

/** [[Icon]] and [[Icon.draws]] — the bitmap icon primitive. */
class IconSpec extends FunSuite:

  private val white = Colour.argb(0xFFFFFFFFL)

  // 4x4, MSB leftmost: rows 1001 / 0110 / 0110 / 1001 — two runs per row,
  // symmetric, exercises run-merge on both sides of a gap.
  private val sample = Icon(4, 4, IArray(0x9, 0x6, 0x6, 0x9))

  private def directRender(icon: Icon, scale: Int, argb: Int, w: Int, h: Int): Vector[Int] =
    val px = Array.fill(w * h)(0)
    val top = 1 << (icon.w - 1)
    for
      row <- 0 until icon.h
      col <- 0 until icon.w
      if (icon.rows(row) & (top >>> col)) != 0
      dy  <- 0 until scale
      dx  <- 0 until scale
    do
      val py = row * scale + dy
      val pxX = col * scale + dx
      if py < h && pxX < w then px(py * w + pxX) = argb
    px.toVector

  for scale <- 1 to 4 do
    test(s"draws through Raster.ints is pixel-for-pixel against a direct render, scale=$scale") {
      val w = sample.w * scale
      val h = sample.h * scale
      val got = new Array[Int](w * h)
      Raster.ints(got, w, h, Clip.of(w, h), Icon.draws(sample, 0, 0, scale, white))
      assertEquals(got.toVector, directRender(sample, scale, white.value, w, h))
    }

  test("an empty icon draws nothing") {
    assertEquals(Icon.draws(Icon(0, 0, IArray.empty), 0, 0, 1, white), Vector.empty)
  }

  test("run merge never overlaps: within a row, rects are disjoint and left to right") {
    val ds = Icon.draws(Icons.Gear, 0, 0, 1, white)
    val rects = ds.collect { case r: Draw.Rect => r }
    rects.groupBy(_.y).values.foreach { row =>
      row.sortBy(_.x).sliding(2).foreach {
        case Seq(a, b) => assert(a.x + a.w <= b.x, s"$a overlaps or touches out of order with $b")
        case _         => ()
      }
    }
  }

  test("scaleFor: floors font.h / icon.h, never below 1") {
    def icon(h: Int) = Icon(1, h, IArray.fill(h)(0))
    assertEquals(Icon.scaleFor(icon(16), Clock.Font), 2)  // 32 / 16
    assertEquals(Icon.scaleFor(icon(20), Clock.Font), 1)  // 32 / 20 floors to 1
    assertEquals(Icon.scaleFor(icon(40), Clock.Font), 1)  // 32 / 40 floors to 0, clamped to 1
  }
