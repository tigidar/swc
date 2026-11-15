package core.chat

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

/** Line ids, the transcript caps, and the one renderer of the overlay and the window. */
class TranscriptRenderSpec extends ScalaCheckSuite:

  private val role: Gen[ChatRole] = Gen.oneOf(ChatRole.values.toSeq)
  private val text: Gen[String] = Gen.choose(0, 60).flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))

  /** One append per step: a query id that only grows, a role, a text. */
  private val appends: Gen[Vector[(Long, ChatRole, String)]] =
    Gen.listOf(Gen.zip(Gen.choose(0, 2).map(_.toLong), role, text)).map { steps =>
      steps.scanLeft((0L, ChatRole.User, "")) { case ((q, _, _), (d, r, t)) => (q + d, r, t) }.drop(1).toVector
    }

  private def fold(steps: Vector[(Long, ChatRole, String)]): Transcript =
    steps.foldLeft(Transcript.empty)((t, s) => t.append(s._1, s._2, s._3))

  private def view(t: Transcript): TranscriptView = new TranscriptView:
    def lines = t.lines
    def pending = None

  test("a LineId is (queryId << 16) | ordinal") {
    val id = LineId(3L, 5)
    assertEquals(id.value, (3L << 16) | 5L)
    assertEquals(id.queryId, 3L)
    assertEquals(id.ordinal, 5)
  }

  test("each query numbers its lines from 0") {
    val t = Transcript.empty.append(1L, ChatRole.User, "q").append(1L, ChatRole.Agent, "a").append(2L, ChatRole.User, "r")
    assertEquals(t.lines.map(_.id), Vector(LineId(1L, 0), LineId(1L, 1), LineId(2L, 0)))
    assertEquals(t.lines.map(_.queryId), Vector(1L, 1L, 2L))
  }

  property("ids are unique, and a line keeps its id across later appends") {
    forAll(appends, appends) { (a, b) =>
      val first = fold(a)
      val after = b.foldLeft(first) { (t, s) => t.append(first.query + s._1, s._2, s._3) }
      val ids = after.lines.map(_.id)
      (ids.distinct == ids) && after.lines.take(first.lines.length) == first.lines
    }
  }

  test("a surviving line keeps its id across the line cap") {
    val full = (0 until TranscriptCap.MaxLines).foldLeft(Transcript.empty)((t, i) => t.append(0L, ChatRole.User, s"l$i"))
    val after = (0 until 5).foldLeft(full)((t, i) => t.append(1L, ChatRole.Agent, s"n$i"))
    assertEquals(after.lines.length, TranscriptCap.MaxLines)
    assertEquals(after.lines.head, full.lines(5))
    assertEquals(after.lines.head.id, LineId(0L, 5))
  }

  test("a surviving line keeps its id across the byte cap, the cap holds, the newest stays") {
    val big = "x" * (300 * 1024)
    val t = (0 until 6).foldLeft(Transcript.empty)((t, _) => t.append(0L, ChatRole.Tool, big))
    assertEquals(t.lines.map(_.id.ordinal), Vector(3, 4, 5))
    assert(t.lines.map(_.text.length.toLong).sum <= TranscriptCap.MaxBytes)
  }

  test("streamed text keeps the line's id and the byte cap") {
    val big = "x" * (600 * 1024)
    val t = Transcript.empty.append(0L, ChatRole.User, big).append(0L, ChatRole.Agent, "a")
    val extended = t.extendLast("b").extendLast(big)
    assertEquals(extended.lines.map(_.id), Vector(LineId(0L, 1)))
    assertEquals(extended.lines.last.text.take(2), "ab")
  }

  test("live ids stay distinct past 2^16 lines of one query: the ordinal wraps, the cap keeps a window of it") {
    val t = (0 until 70000).foldLeft(Transcript.empty)((t, _) => t.copy(lines = t.lines.takeRight(1)).append(0L, ChatRole.Tool, "x"))
    assertEquals(t.ordinal, 70000)
    assertEquals(t.lines.last.id.ordinal, 69999 & 0xFFFF)
    assertEquals(t.lines.map(_.id).distinct.length, t.lines.length)
  }

  property("both caps hold after any appends") {
    forAll(appends) { a =>
      val t = fold(a)
      t.lines.length <= TranscriptCap.MaxLines && t.lines.map(_.text.getBytes("UTF-8").length.toLong).sum <= TranscriptCap.MaxBytes
    }
  }

  property("a selected set renders exactly those rows flagged, wrapped rows included") {
    forAll(appends.suchThat(_.nonEmpty), Gen.choose(1, 40)) { (a, columns) =>
      val t = fold(a)
      val chosen = t.lines.map(_.id).zipWithIndex.collect { case (id, i) if i % 2 == 0 => id }.toSet
      val rows = TranscriptRender.rows(view(t), columns, 100000, 0, chosen)
      rows.forall(r => r.selected == chosen.contains(r.id)) &&
        rows.map(_.id).distinct.toSet == t.lines.map(_.id).toSet
    }
  }

  property("scroll clamps: the top and the bottom, any offset, never more than `rows` rows") {
    forAll(appends, Gen.choose(1, 40), Gen.choose(0, 30), Gen.choose(-100, 100000)) { (a, columns, rows, scroll) =>
      val v = view(fold(a))
      val all = TranscriptRender.rows(v, columns, 1000000, 0, Set.empty)
      val shown = TranscriptRender.rows(v, columns, rows, scroll, Set.empty)
      val clamped = math.min(math.max(0, scroll), math.max(0, all.length - rows))
      shown == all.slice(math.max(0, all.length - clamped - rows), all.length - clamped)
    }
  }

  property("scrollTo shows the line's first row, and leaves a visible line where it is") {
    forAll(appends.suchThat(_.nonEmpty), Gen.choose(1, 40), Gen.choose(1, 30), Gen.choose(0, 200), Gen.posNum[Int]) {
      (a, columns, rows, scroll, pick) =>
        val t = fold(a)
        val v = view(t)
        val id = t.lines(pick % t.lines.length).id
        val to = TranscriptRender.scrollTo(v, columns, rows, scroll, id)
        val shown = TranscriptRender.rows(v, columns, rows, to, Set.empty)
        val before = TranscriptRender.rows(v, columns, rows, scroll, Set.empty)
        val all = TranscriptRender.rows(v, columns, 1000000, 0, Set.empty)
        val firstRow = all.indexWhere(_.id == id)
        val top = TranscriptRender.rows(v, columns, 1000000, 0, Set.empty).length - to - shown.length
        (firstRow >= top && firstRow < top + shown.length) :| s"first row $firstRow, shown from $top" &&
          (if before.count(_.id == id) == all.count(_.id == id) then shown == before else true) :| "a fully visible line moved"
    }
  }

  test("ChatState is a TranscriptView: ids follow the appends and survive its cap") {
    val st = (0 until TranscriptCap.MaxLines + 3).foldLeft(ChatState.empty)((s, i) => s.append(ChatLine(ChatRole.User, s"l$i")))
    assertEquals(st.lines.length, TranscriptCap.MaxLines)
    assertEquals(st.lines.head.id.value, 3L)
    assertEquals(st.lines.head.text, "l3")
    val next = st.append(ChatLine(ChatRole.Agent, "new"))
    assertEquals(next.lines.head.id.value, 4L)
    assertEquals(next.lines(0).text, "l4")
    assertEquals(next.lines.last.id.value, TranscriptCap.MaxLines.toLong + 3L)
    assertEquals(next.pending, None)
  }

  test("the overlay and the window render one text through TranscriptRender") {
    val lines = Vector(ChatLine(ChatRole.User, "q" * 100), ChatLine(ChatRole.Agent, "a\u001b[31m\nb"))
    val overlay = ChatState(transcript = lines)
    val window = ChatWindowState(transcript = Transcript.of(lines))
    val a = TranscriptRender.rows(overlay, 80, 10, 0, Set.empty).map(r => (r.role, r.text))
    val b = TranscriptRender.rows(window, 80, 10, 0, Set.empty).map(r => (r.role, r.text))
    assertEquals(a, b)
    assertEquals(ChatLayout.render(overlay).init.takeRight(a.length).map(l => (l.role, l.text)), a)
  }
