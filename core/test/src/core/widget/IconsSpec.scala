package core.widget

import munit.FunSuite

/** [[Icons.Gear]], the panel's settings icon. */
class IconsSpec extends FunSuite:

  private def bitsOf(row: Int, w: Int): Vector[Int] =
    (0 until w).map(c => (row >>> (w - 1 - c)) & 1).toVector

  test("Gear is 16x16") {
    assertEquals(Icons.Gear.w, 16)
    assertEquals(Icons.Gear.h, 16)
    assertEquals(Icons.Gear.rows.length, 16)
  }

  test("Gear is left/right symmetric: every row reads the same forwards and backwards") {
    Icons.Gear.rows.foreach { row =>
      val bits = bitsOf(row, Icons.Gear.w)
      assertEquals(bits, bits.reverse)
    }
  }

  test("Gear is top/bottom symmetric: row i equals row (h - 1 - i)") {
    val h = Icons.Gear.h
    (0 until h).foreach(i => assertEquals(Icons.Gear.rows(i), Icons.Gear.rows(h - 1 - i)))
  }

  test("Gear has a centre hole: the middle two columns of the middle rows are clear") {
    val w = Icons.Gear.w
    Vector(Icons.Gear.h / 2 - 1, Icons.Gear.h / 2).foreach { row =>
      val bits = bitsOf(Icons.Gear.rows(row), w)
      assertEquals(bits(w / 2 - 1), 0)
      assertEquals(bits(w / 2), 0)
    }
  }

  test("Gear is neither empty nor solid") {
    val lit = Icons.Gear.rows.map(r => bitsOf(r, Icons.Gear.w).sum).sum
    assert(lit > 0 && lit < Icons.Gear.w * Icons.Gear.h)
  }
