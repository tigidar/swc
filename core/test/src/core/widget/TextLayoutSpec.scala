package core.widget

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

/** The wrap/scroll lifted from ChatLayoutSpec, plus properties. */
class TextLayoutSpec extends ScalaCheckSuite:

  test("wrap keeps a short line whole") {
    assertEquals(TextLayout.wrap("hello", 80), Vector("hello"))
  }

  test("wrap breaks at the last space that fits") {
    assertEquals(TextLayout.wrap("aaa bbb ccc", 7), Vector("aaa bbb", "ccc"))
  }

  test("wrap cuts a word longer than the width hard") {
    assertEquals(TextLayout.wrap("abcdefghij", 4), Vector("abcd", "efgh", "ij"))
  }

  test("wrap splits at newlines and keeps empty lines") {
    assertEquals(TextLayout.wrap("a\n\nb", 80), Vector("a", "", "b"))
    assertEquals(TextLayout.wrap("", 80), Vector(""))
  }

  test("every wrapped row fits the width") {
    val text = ("word " * 100) + ("x" * 170)
    val rows = TextLayout.wrap(text, 80)
    assert(rows.forall(_.length <= 80))
    assertEquals(rows.mkString.replace(" ", ""), text.replace(" ", ""))
  }

  test("scroll takes the last rows, shifted up by the offset, clamped") {
    val lines = (1 to 10).toVector
    assertEquals(TextLayout.scroll(lines, 3, 0), Vector(8, 9, 10))
    assertEquals(TextLayout.scroll(lines, 3, 2), Vector(6, 7, 8))
    assertEquals(TextLayout.scroll(lines, 3, 99), Vector(1, 2, 3))
    assertEquals(TextLayout.scroll(lines, 20, 5), lines)
  }

  test("filter replaces what the font has no glyph for, controls included") {
    // One Latin-1 font for both shells — `é` passes, a tab, `€` and
    // anything above 0xFF do not (`has` stays the 32..255 range test).
    assertEquals(TextLayout.filter("é\ta"), "é?a")
    assertEquals(TextLayout.filter("é\ta", CellFont.Spleen16x32), "é?a")
    assertEquals(TextLayout.filter("a€─"), "a??")
    assertEquals(TextLayout.filter("\u0001b", replacement = ' '), " b")
  }

  test("CellFont grid metrics") {
    val f = CellFont.Spleen16x32
    assertEquals(f.columns(1280), 80)
    assertEquals(f.rows(768), 24)
    assertEquals(f.textSize("12:30"), core.geometry.Size(80, 32))
    assertEquals(TextLayout.fit(40, 584, f), 34)
  }

  private val text: Gen[String] =
    Gen.listOf(Gen.frequency(8 -> Gen.alphaNumChar, 3 -> Gen.const(' '), 1 -> Gen.const('\n'))).map(_.mkString)
  private val cols = Gen.choose(1, 40)

  property("wrap never produces a line longer than columns") {
    forAll(text, cols) { (t, c) => TextLayout.wrap(t, c).forall(_.length <= c) }
  }

  property("wrap then join equals the input modulo inserted breaks") {
    forAll(text, cols) { (t, c) =>
      // A break either consumes the one space it replaced or cuts a word
      // hard; spaces and newlines aside, no character is lost or added.
      TextLayout.wrap(t, c).mkString.filterNot(_ == ' ') == t.filterNot(ch => ch == ' ' || ch == '\n')
    }
  }

  property("wrap keeps the newline structure: one or more rows per input line") {
    forAll(text, cols) { (t, c) => TextLayout.wrap(t, c).length >= t.count(_ == '\n') + 1 }
  }

  property("scroll offset is clamped: any offset yields a window of the content, never more than rows") {
    forAll(Gen.choose(0, 50), Gen.choose(0, 30), Gen.choose(-100, 100)) { (n, rows, off) =>
      val lines = (0 until n).toVector
      val out   = TextLayout.scroll(lines, rows, off)
      val clamp = math.min(math.max(0, off), TextLayout.maxScroll(n, rows))
      out.length == math.min(n, rows) &&
        out == lines.slice(n - clamp - out.length, n - clamp)
    }
  }
