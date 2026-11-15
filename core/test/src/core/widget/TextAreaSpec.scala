package core.widget

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

/** The agentica window's editor — cursor bounds, edit laws, wrap width, the 64 KiB cap. */
class TextAreaSpec extends ScalaCheckSuite:

  private val printable: Gen[Char] =
    Gen.frequency(8 -> Gen.alphaNumChar, 2 -> Gen.const(' '), 1 -> Gen.choose(' ', 'ÿ'), 1 -> Gen.choose('一', '龥'))

  private val text: Gen[String] =
    Gen.listOf(Gen.frequency(10 -> printable, 1 -> Gen.const('\n'))).map(_.mkString)

  private val input: Gen[WidgetInput] = Gen.oneOf(
    printable.map(WidgetInput.Character(_)),
    Gen.choose('\u0000', '\u001f').map(WidgetInput.Character(_)),
    Gen.oneOf(WidgetInput.Backspace, WidgetInput.Delete, WidgetInput.Left, WidgetInput.Right, WidgetInput.Home,
      WidgetInput.End, WidgetInput.Submit, WidgetInput.Cancel, WidgetInput.Up, WidgetInput.Down))

  /** Any reachable area: a text, then a sequence of edits and newlines. */
  private val area: Gen[TextArea] =
    for
      t  <- text
      es <- Gen.listOf(Gen.option(input))
    yield es.foldLeft(TextArea.of(t))((a, e) => e.fold(a.newLine)(a.handle))

  property("the cursor stays in [0, length] under every input") {
    forAll(area, Gen.listOf(Gen.option(input))) { (a0, es) =>
      es.scanLeft(a0)((a, e) => e.fold(a.newLine)(a.handle)).forall(a => a.cursor >= 0 && a.cursor <= a.length)
    }
  }

  property("Backspace after insert(c) is the identity (printable c, below the cap)") {
    forAll(area, printable) { (a, c) =>
      a.insert(c).backspace == a
    }
  }

  property("Backspace after newLine is the identity") {
    forAll(area)(a => a.newLine.backspace == a)
  }

  property("insert(c) puts c at the cursor and moves it one right") {
    forAll(area, printable) { (a, c) =>
      val b = a.insert(c)
      b.text == a.text.take(a.cursor) + c + a.text.drop(a.cursor) && b.cursor == a.cursor + 1
    }
  }

  property("Home and End are idempotent and stay on the cursor's line") {
    forAll(area) { a =>
      val h = a.home
      val e = a.end
      h.home == h && e.end == e && h.cursor <= a.cursor && a.cursor <= e.cursor &&
        !a.text.slice(h.cursor, a.cursor).contains('\n') && !a.text.slice(a.cursor, e.cursor).contains('\n') &&
        (h.cursor == 0 || a.text(h.cursor - 1) == '\n') && (e.cursor == a.length || a.text(e.cursor) == '\n')
    }
  }

  property("Left/Right move by one within bounds and leave the text alone") {
    forAll(area) { a =>
      a.left.text == a.text && a.right.text == a.text &&
        a.left.cursor == math.max(0, a.cursor - 1) && a.right.cursor == math.min(a.length, a.cursor + 1)
    }
  }

  property("control characters and the owner's keys leave the area unchanged") {
    forAll(area, Gen.choose('\u0000', '\u001f')) { (a, c) =>
      a.insert(c) == a &&
        Seq(WidgetInput.Submit, WidgetInput.Cancel, WidgetInput.Up, WidgetInput.Down).forall(a.handle(_) == a)
    }
  }

  property("wrapped rows never exceed the column count") {
    forAll(area, Gen.choose(-3, 120)) { (a, cols) =>
      a.wrap(cols).forall(_.length <= math.max(1, cols))
    }
  }

  test("at the 64 KiB cap further input is dropped and the buffer is unchanged") {
    val full = TextArea.of("x" * TextArea.MaxBytes)
    assertEquals(full.length, TextArea.MaxBytes)
    assertEquals(full.insert('y'), full)
    assertEquals(full.newLine, full)
    assertEquals(full.handle(WidgetInput.Character('é')), full)
    assertEquals(full.home.insert('y'), full.home)
    // A multi-byte char that would cross the cap is dropped even with one byte left.
    val oneLeft = TextArea.of("x" * (TextArea.MaxBytes - 1))
    assertEquals(oneLeft.insert('é'), oneLeft)
    assertEquals(oneLeft.insert('y').length, TextArea.MaxBytes)
    // Room again after a Backspace.
    assertEquals(full.backspace.insert('z').text, "x" * (TextArea.MaxBytes - 1) + "z")
  }

  property("the UTF-8 size never exceeds the cap") {
    forAll(Gen.listOfN(40, Gen.oneOf('é', '一', 'x'))) { cs =>
      val start = TextArea.of("x" * (TextArea.MaxBytes - 20))
      val a = cs.foldLeft(start)(_.insert(_))
      a.text.getBytes("UTF-8").length <= TextArea.MaxBytes
    }
  }

  // ── Paste ──

  test("paste sanitises control codes and inserts at the cursor") {
    val a = TextArea.of("ab").left
    val b = a.paste("x\u0001y\nz\u007f")
    assertEquals(b.text, "axy\nzb")
    assertEquals(b.cursor, a.cursor + 4)
  }

  test("paste over the cap keeps the first MaxBytes - bytes of the sanitised text") {
    val full = TextArea.of("x" * (TextArea.MaxBytes - 3))
    val b = full.paste("abcdef")
    assertEquals(b.text, "x" * (TextArea.MaxBytes - 3) + "abc")
    assertEquals(b.length, TextArea.MaxBytes)
    assertEquals(full.paste("y" * 10).paste("z" * 10), full.paste("y" * 10))
  }

  test("paste at the cap is the identity; paste of an empty or fully-sanitised string is too") {
    val full = TextArea.of("x" * TextArea.MaxBytes)
    assertEquals(full.paste("more"), full)
    val a = TextArea.of("ab")
    assertEquals(a.paste(""), a)
    assertEquals(a.paste("\u0001\u007f"), a)
  }

  property("paste never grows the buffer past the cap") {
    forAll(area, Gen.listOf(printable)) { (a, cs) =>
      a.paste(cs.mkString).text.getBytes("UTF-8").length <= TextArea.MaxBytes
    }
  }

  test("paste never splits a surrogate pair at the cap, even measuring it wrong by 2 bytes either way") {
    // U+1F600 "😀": 2 UTF-16 chars, 4 UTF-8 bytes. A naive per-char (not per-code-point) byte
    // count treats each half as its own invalid, 3-byte-replacement sequence (6 total) and can
    // cut the buffer between them — U+1F600's low surrogate alone re-encodes to U+FFFD (3
    // bytes), not the 1 byte the cut assumed, growing the result past the cap.
    val emoji = "😀"
    val full = TextArea.of("x" * (TextArea.MaxBytes - 2))
    val b = full.paste(emoji)
    assertEquals(b.text, "x" * (TextArea.MaxBytes - 2)) // no room for 4 bytes: dropped whole
    assertEquals(b.text.getBytes("UTF-8").length, TextArea.MaxBytes - 2)
    val withRoom = TextArea.of("x" * (TextArea.MaxBytes - 4))
    val c = withRoom.paste(emoji + "y")
    assertEquals(c.text, "x" * (TextArea.MaxBytes - 4) + emoji) // the 'y' has no room left
    assertEquals(c.text.getBytes("UTF-8").length, TextArea.MaxBytes)
  }

  property("paste never grows the buffer past the cap, even pasting raw (possibly ill-formed) UTF-16") {
    forAll(area, Gen.listOf(Gen.choose(Char.MinValue, Char.MaxValue))) { (a, cs) =>
      a.paste(cs.mkString).text.getBytes("UTF-8").length <= TextArea.MaxBytes
    }
  }

  test("Home/End act on the cursor's line") {
    val a = TextArea.of("ab\ncd\nef").left.left.left // cursor between 'd' and '\n' … at index 5
    assertEquals(a.cursor, 5)
    assertEquals(a.home.cursor, 3)
    assertEquals(a.end.cursor, 5)
    assertEquals(TextArea.of("ab\ncd").home.cursor, 3)
    assertEquals(TextArea.empty.home, TextArea.empty)
  }

  // ── cursorRowCol, the caret's display position after wrap ──

  test("cursorRowCol: start, middle and end of a one-row line") {
    assertEquals(TextArea.cursorRowCol("hello", 0, 10), (0, 0))
    assertEquals(TextArea.cursorRowCol("hello", 2, 10), (0, 2))
    assertEquals(TextArea.cursorRowCol("hello", 5, 10), (0, 5))
  }

  test("cursorRowCol: just after a newline sits at the start of the next row") {
    assertEquals(TextArea.cursorRowCol("ab\ncd", 2, 10), (0, 2))
    assertEquals(TextArea.cursorRowCol("ab\ncd", 3, 10), (1, 0))
  }

  test("cursorRowCol: a dropped wrap space keeps the end of the row above; just past it starts the next") {
    // TextLayout.wrap("hello world foo", 10) == Vector("hello", "world foo"): the space at offset 5 is dropped.
    assertEquals(TextLayout.wrap("hello world foo", 10), Vector("hello", "world foo"))
    assertEquals(TextArea.cursorRowCol("hello world foo", 5, 10), (0, 5))
    assertEquals(TextArea.cursorRowCol("hello world foo", 6, 10), (1, 0))
  }

  test("cursorRowCol: a hard cut with no space to drop hands the boundary straight to the next row") {
    // No space within the first 10 characters: TextLayout.wrap("abcdefghijklmnop", 10) == Vector("abcdefghij", "klmnop").
    assertEquals(TextLayout.wrap("abcdefghijklmnop", 10), Vector("abcdefghij", "klmnop"))
    assertEquals(TextArea.cursorRowCol("abcdefghijklmnop", 10, 10), (1, 0))
  }

  test("cursorRowCol: the column never reaches columns, even at the very end of a full-width last row") {
    assertEquals(TextArea.cursorRowCol("abcdefghij", 10, 10), (0, 9))
  }

  property("cursorRowCol: the column stays within [0, columns) and the row within the wrapped line count") {
    forAll(area, Gen.choose(1, 40)) { (a, cols) =>
      val (row, col) = TextArea.cursorRowCol(a.text, a.cursor, cols)
      val rows = TextLayout.wrap(a.text, cols)
      col >= 0 && col < math.max(1, cols) && row >= 0 && row < rows.length
    }
  }

  // ── Delete ──

  test("delete removes the code unit after the cursor at the start, middle and end; a no-op at the end") {
    val full = TextArea.of("abc")
    assertEquals(full.home.delete.text, "bc")
    assertEquals(full.home.delete.cursor, 0)
    assertEquals(full.home.right.delete.text, "ac")
    assertEquals(full.home.right.delete.cursor, 1)
    assertEquals(full.delete, full)
  }

  property("delete after Left after insert(c) is the identity (printable c, below the cap)") {
    forAll(area, printable) { (a, c) =>
      a.insert(c).left.delete == a
    }
  }

  // ── offsetAt, the inverse of cursorRowCol ──

  test("offsetAt: start, middle and end of a one-row line") {
    assertEquals(TextArea.offsetAt("hello", 0, 0, 10), 0)
    assertEquals(TextArea.offsetAt("hello", 0, 2, 10), 2)
    assertEquals(TextArea.offsetAt("hello", 0, 5, 10), 5)
  }

  test("offsetAt: row 1 col 0 is just after the newline") {
    assertEquals(TextArea.offsetAt("ab\ncd", 1, 0, 10), 3)
  }

  test("offsetAt clamps the column to the row's own length") {
    assertEquals(TextArea.offsetAt("ab\ncd", 0, 99, 10), 2)
    assertEquals(TextArea.offsetAt("ab\ncd", 1, 99, 10), 5)
  }

  test("offsetAt clamps the row into the wrapped line count") {
    assertEquals(TextArea.offsetAt("ab", -1, 0, 10), 0)
    assertEquals(TextArea.offsetAt("ab", 5, 0, 10), 0)
  }

  property("offsetAt is cursorRowCol's inverse except at a dropped wrap space, a full-width line's newline, or the capped end of a full-width last row") {
    forAll(area, Gen.choose(1, 40)) { (a, cols) =>
      val width = math.max(1, cols)
      val (row, col) = TextArea.cursorRowCol(a.text, a.cursor, cols)
      // A row exactly `width` wide leaves no representable column for the position right
      // after it: a dropped wrap space, a '\n' ending a full-width line, or (no further
      // row to claim it) the end of the text.
      val gapAfterFullWidthRow = a.text.lift(a.cursor).exists(c => c == ' ' || c == '\n')
      val wrapped = TextLayout.wrap(a.text, cols)
      val cappedEnd = a.cursor == a.text.length && wrapped.lastOption.exists(_.length == width)
      TextArea.offsetAt(a.text, row, col, cols) == a.cursor || gapAfterFullWidthRow || cappedEnd
    }
  }

  // ── up/down, cursor movement by wrapped row ──

  test("up/down cross a hard newline, to the same display column") {
    val a = TextArea.of("ab\ncd").left.left // cursor 3: row 1, col 0
    assertEquals(a.cursor, 3)
    assertEquals(a.up(10).cursor, 0)
    assertEquals(a.up(10).down(10).cursor, 3)
  }

  test("down onto a shorter row clamps to that row's length") {
    val a = TextArea.of("abc\nde").left.left.left.left // cursor 2: row 0, col 2
    assertEquals(a.cursor, 2)
    assertEquals(a.down(10).cursor, 6) // row 1 ("de") is only 2 long: clamped to its end
  }

  test("up/down cross a soft wrap, to the same display column") {
    // TextLayout.wrap("hello world foo", 10) == Vector("hello", "world foo"); row 1 starts at offset 6.
    val a = TextArea.of("hello world foo").home.right.right.right // cursor 3: row 0, col 3
    assertEquals(a.cursor, 3)
    assertEquals(a.down(10).cursor, 9)
    assertEquals(a.down(10).up(10).cursor, 3)
  }

  test("up is a no-op on the first row; down is a no-op on the last") {
    val a = TextArea.of("ab")
    assertEquals(a.up(10), a)
    assertEquals(a.down(10), a)
  }

  property("up/down leave the text alone and keep the cursor in [0, length]") {
    forAll(area, Gen.choose(1, 40)) { (a, cols) =>
      val u = a.up(cols)
      val d = a.down(cols)
      u.text == a.text && d.text == a.text &&
        u.cursor >= 0 && u.cursor <= a.length && d.cursor >= 0 && d.cursor <= a.length
    }
  }
