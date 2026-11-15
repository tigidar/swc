package core.chat

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

import core.agent.{LineReader, LinkEvent, SessionId}
import core.geometry.{Point, Rect}
import core.ipc.{AgentRequest, ChatEvent, ConnectorItem, ConnectorUsage, GraphBookmark, GraphConversation, GraphNode, GraphSnapshot, SessionItem}
import core.widget.{CellFont, Draw, TextArea, WidgetInput}

/** The agentica window's regions partition the grid; every draw stays on it. */
class ChatWindowSpec extends ScalaCheckSuite:

  private val layout: Gen[(Int, Int, Int, Int)] =
    for
      sidebar <- Gen.choose(1, 40)
      input   <- Gen.choose(1, 10)
      cols    <- Gen.choose(sidebar + 20, sidebar + 200)
      rows    <- Gen.choose(input + 4, input + 80)
    yield (cols, rows, sidebar, input)

  private val text: Gen[String] =
    Gen.listOf(Gen.frequency(8 -> Gen.alphaNumChar, 2 -> Gen.const(' '), 1 -> Gen.const('\n'),
      1 -> Gen.choose('\u0000', '\u001f'), 1 -> Gen.choose(' ', '一'))).map(_.mkString)

  private val line: Gen[ChatLine] =
    for
      role <- Gen.oneOf(ChatRole.values.toSeq)
      t    <- text
    yield ChatLine(role, t)

  private val state: Gen[ChatWindowState] =
    for
      lines   <- Gen.listOfN(30, line)
      n       <- Gen.choose(0, 30)
      input   <- text
      scroll  <- Gen.choose(-5, 200)
      pending <- Gen.option(Gen.choose(0L, 9L))
      agent   <- Gen.oneOf(AgentStatus.NotEnabled, AgentStatus.Connected)
      model   <- Gen.option(Gen.alphaStr)
      act     <- Gen.oneOf(true, false)
    yield ChatWindowState(Transcript.of(lines.take(n).toVector), TextArea.of(input), scroll, pending, 0L, agent, model, act)

  private val font: Gen[CellFont] = Gen.oneOf(CellFont.Spleen16x32, CellFont.Spleen8x16)

  property("at or above the minimum the three regions partition the grid minus the separator column and row") {
    forAll(layout) { case (cols, rows, sidebar, input) =>
      val rg = ChatWindow.regions(cols, rows, sidebar, input)
      val sepRow = rows - input - 1
      val bad = for
        y <- 0 until rows
        x <- 0 until cols
        p = Point(x, y)
        hits = Seq(rg.sidebar, rg.transcript, rg.input).count(_.contains(p))
        separator = x == sidebar || (y == sepRow && x > sidebar)
        if hits != (if separator then 0 else 1)
      yield (x, y)
      (bad.isEmpty :| s"cells covered wrongly: ${bad.take(5)} for $rg") &&
        (rg.sidebar.w == sidebar) && (rg.input.h == input) && (rg.transcript.h == rows - input - 1)
    }
  }

  property("below the minimum every region is clamped into the grid") {
    forAll(Gen.choose(0, 40), Gen.choose(0, 12)) { (cols, rows) =>
      val rg = ChatWindow.regions(cols, rows)
      Seq(rg.sidebar, rg.transcript, rg.input).forall(r =>
        r.w >= 0 && r.h >= 0 && r.x >= 0 && r.y >= 0 && r.x + r.w <= cols && r.y + r.h <= rows)
    }
  }

  private def inside(d: Draw, w: Int, h: Int, f: CellFont): Boolean = d match
    case Draw.Rect(x, y, rw, rh, _)  => x >= 0 && y >= 0 && rw > 0 && rh > 0 && x + rw <= w && y + rh <= h
    case Draw.Text(x, y, s, _)       => x >= 0 && y >= 0 && x + s.length * f.w <= w && y + f.h <= h
    case Draw.Glyphs(x, y, cs, _)    => x >= 0 && y >= 0 && x + cs.length * f.w <= w && y + f.h <= h

  property("every draw stays inside (0, 0, cols, rows) of the font's cells") {
    forAll(layout, state, font) { case ((cols, rows, sidebar, input), s, f) =>
      val ds = ChatWindow.draws(s, f, cols, rows, sidebar, input)
      val out = ds.filterNot(inside(_, cols * f.w, rows * f.h, f))
      out.isEmpty :| s"outside ${cols}x$rows cells of ${f.w}x${f.h}: ${out.take(3)}"
    }
  }

  property("draws stay on the grid at any size, the minimum included or not") {
    forAll(Gen.choose(0, 60), Gen.choose(0, 15), state) { (cols, rows, s) =>
      ChatWindow.draws(s, CellFont.Spleen16x32, cols, rows)
        .forall(inside(_, cols * 16, rows * 32, CellFont.Spleen16x32))
    }
  }

  test("the empty window: sidebar text, no transcript run, the prompt in the input region") {
    val f  = CellFont.Spleen16x32
    val ds = ChatWindow.draws(ChatWindowState.empty.copy(agent = AgentStatus.Connected), f, 80, 25)
    val texts = ds.collect { case t: Draw.Text => t }
    assertEquals(texts.filter(_.x == 0).map(_.s), ChatWindow.sidebarLines(ChatWindowState.empty.copy(agent = AgentStatus.Connected)).map(_.take(18)) ++
      Vector("v Connectors", "v Conversations", "v Agents", "> Status"))
    assertEquals(texts.filter(_.x > 0).map(_.s), Vector("> "))
    assertEquals(texts.filter(_.x > 0).head.y, (25 - 3) * f.h)
    assert(!texts.exists(_.style.fg == ChatLayout.colour(ChatRole.Agent)))
    assert(ds.exists { case Draw.Rect(0, 0, w, h, c) => w == 18 * f.w && h == 25 * f.h && c == ChatWindow.SidebarBackground; case _ => false })
  }

  test("transcript rows are bottom-anchored above the separator row and keep their role colours") {
    val s  = ChatWindowState(transcript = Transcript.of(Vector(ChatLine(ChatRole.User, "q"), ChatLine(ChatRole.Agent, "a"))), agent = AgentStatus.Connected)
    val f  = CellFont.Spleen8x16
    val ds = ChatWindow.draws(s, f, 60, 20).collect { case t: Draw.Text if t.x == 19 * f.w => t }
    val transcriptRows = 20 - 3 - 1
    assertEquals(ds.map(t => (t.s, t.y / f.h, t.style.fg)).take(2), Vector(
      ("q", transcriptRows - 2, ChatLayout.colour(ChatRole.User)),
      ("a", transcriptRows - 1, ChatLayout.colour(ChatRole.Agent))))
  }

  test("the sidebar names the model and the agent status") {
    val s = ChatWindowState(model = Some("stub"), pending = Some(3L), agent = AgentStatus.Connected)
    assertEquals(ChatWindow.sidebarLines(s), Vector("agentica", "model: stub", "status: waiting", "agent: connected"))
    assertEquals(ChatWindow.sidebarLines(ChatWindowState.empty).last, "agent: not enabled")
  }

  test("regions at the design's defaults") {
    assertEquals(ChatWindow.regions(80, 25), Regions(Rect(0, 0, 18, 25), Rect(19, 0, 61, 21), Rect(19, 22, 61, 3)))
  }

  // ── Handle ──

  private def typed(text: String): ChatWindowState = ChatWindowState(input = TextArea.of(text), agent = AgentStatus.Connected)
  private val submit = WindowInput.Key(WidgetInput.Submit)
  private val escape = WindowInput.Key(WidgetInput.Cancel)

  test("Submit with a non-empty buffer and nothing pending emits one Query, sets pending, appends the user line") {
    val (s, out) = ChatWindow.handle(typed("hello\nthere").copy(nextId = 7L, scroll = 4), submit)
    assertEquals(out, Vector(AgentRequest.Query(7L, "hello\nthere")))
    assertEquals(s.pending, Some(7L))
    assertEquals(s.nextId, 8L)
    assertEquals(s.transcript.chatLines, Vector(ChatLine(ChatRole.User, "hello\nthere")))
    assertEquals(s.input, TextArea.empty)
    assertEquals(s.scroll, 0)
  }

  test("Submit while pending, or with a blank buffer, emits nothing and changes nothing") {
    val pending = typed("again").copy(pending = Some(3L), nextId = 4L)
    assertEquals(ChatWindow.handle(pending, submit), (pending, Vector.empty))
    val blank = typed("  \n ")
    assertEquals(ChatWindow.handle(blank, submit), (blank, Vector.empty))
  }

  test("Escape while pending emits Cancel(id) and clears pending; otherwise it is the identity") {
    val pending = typed("x").copy(pending = Some(5L), nextId = 6L)
    val (s, out) = ChatWindow.handle(pending, escape)
    assertEquals(out, Vector(AgentRequest.Cancel(5L)))
    assertEquals(s, pending.copy(pending = None))
    val idle = typed("draft")
    assertEquals(ChatWindow.handle(idle, escape), (idle, Vector.empty))
  }

  property("Escape with nothing pending is the identity on any state") {
    forAll(state) { s0 =>
      val s = s0.copy(pending = None)
      ChatWindow.handle(s, escape) == (s, Vector.empty)
    }
  }

  test("NewLine and characters edit the input; the input rows grow by one") {
    val region = ChatWindow.regions(80, 25).input
    val one = Seq('a', 'b').foldLeft(ChatWindowState.empty)((s, c) =>
      ChatWindow.handle(s, WindowInput.Key(WidgetInput.Character(c)))._1)
    val two = ChatWindow.handle(ChatWindow.handle(one, WindowInput.NewLine)._1, WindowInput.Key(WidgetInput.Character('c')))._1
    assertEquals(two.input.text, "ab\nc")
    assertEquals(ChatWindow.inputLines(one, region), Vector("> ab"))
    assertEquals(ChatWindow.inputLines(two, region), Vector("> ab", "c"))
  }

  test("Paste edits the input, sanitised, like a key would") {
    val (s, out) = ChatWindow.handle(typed("ab"), WindowInput.Paste("x\u0001y"))
    assertEquals(out, Vector.empty)
    assertEquals(s.input.text, "abxy")
  }

  // ── Up/Down, Delete, Ctrl+U in the editor ──

  test("Up/Down with editor focus move input.cursor to the same wrapped row; a no-op past the first/last") {
    // regions(13, 25, 0, 3).input.w == 12; TextLayout.wrap("hello world foo", 12) ==
    // Vector("hello world", "foo"): row 0 offsets [0, 11), row 1 offsets [12, 15).
    val s = typed("hello world foo")
    assertEquals(s.input.cursor, 15) // row 1, col 3 (the end of the buffer)
    val (down, downOut) = ChatWindow.handle(s, WindowInput.Key(WidgetInput.Down), 13, 25, 0, 3)
    assertEquals((down, downOut), (s, Vector.empty)) // already the last row
    val (up, upOut) = ChatWindow.handle(s, WindowInput.Key(WidgetInput.Up), 13, 25, 0, 3)
    assertEquals(upOut, Vector.empty)
    assertEquals(up.input.text, s.input.text)
    assertEquals(up.input.cursor, 3) // row 0, same column 3
    val (upAgain, _) = ChatWindow.handle(up, WindowInput.Key(WidgetInput.Up), 13, 25, 0, 3)
    assertEquals(upAgain, up) // already the first row
    val (back, _) = ChatWindow.handle(up, WindowInput.Key(WidgetInput.Down), 13, 25, 0, 3)
    assertEquals(back.input.cursor, 15)
  }

  test("Delete in the editor removes the code unit after the cursor") {
    val s = typed("ab").copy(input = TextArea.of("ab").home)
    val (d, out) = ChatWindow.handle(s, WindowInput.Key(WidgetInput.Delete))
    assertEquals(out, Vector.empty)
    assertEquals(d.input.text, "b")
  }

  test("ClearInput empties the editor and sends nothing; unchanged with the sidebar or transcript focused") {
    val s = typed("hello")
    val (cleared, out) = ChatWindow.handle(s, WindowInput.ClearInput)
    assertEquals(out, Vector.empty)
    assertEquals(cleared.input, TextArea.empty)
    val onSidebar = ChatWindow.handle(s, WindowInput.FocusNext)._1
    assertEquals(ChatWindow.handle(onSidebar, WindowInput.ClearInput), (onSidebar, Vector.empty))
    val onTranscript = focused(s)
    assertEquals(ChatWindow.handle(onTranscript, WindowInput.ClearInput), (onTranscript, Vector.empty))
  }

  test("the submitted user line is drawn in the user colour, the editor text in InputText") {
    val f = CellFont.Spleen16x32
    val (s, _) = ChatWindow.handle(typed("what is the time?"), submit)
    val texts = ChatWindow.draws(s, f, 80, 25).collect { case t: Draw.Text if t.x > 0 => t }
    assert(texts.exists(t => t.s == "what is the time?" && t.style.fg == ChatLayout.colour(ChatRole.User)), texts)
    assert(texts.exists(t => t.s == "> " && t.style.fg == ChatWindow.InputText), texts)
    assertNotEquals(ChatWindow.InputText, ChatLayout.colour(ChatRole.User))
    val before = ChatWindow.draws(typed("what is the time?"), f, 80, 25)
    assert(!before.exists { case t: Draw.Text => t.style.fg == ChatLayout.colour(ChatRole.User); case _ => false })
  }

  // ── The caret ──

  private def caretCells(s: ChatWindowState, f: CellFont = CellFont.Spleen16x32, cols: Int = 80, rows: Int = 25,
      sidebarCols: Int = ChatWindow.SidebarCols, inputRows: Int = ChatWindow.InputRows): Vector[Draw.Rect] =
    ChatWindow.draws(s, f, cols, rows, sidebarCols, inputRows).collect {
      case r @ Draw.Rect(_, _, _, _, c) if c == ChatWindow.InputCaret => r
    }

  private def activeEditor(input: TextArea): ChatWindowState = ChatWindowState(input = input, activated = true)

  test("caret cell drawn at TextArea.cursor's display position: start, middle, end, after NewLine") {
    val f = CellFont.Spleen16x32
    val region = ChatWindow.regions(80, 25).input
    def at(a: TextArea, col: Int, row: Int): Unit =
      assertEquals(caretCells(activeEditor(a)),
        Vector(Draw.Rect((region.x + col) * f.w, (region.y + row) * f.h, f.w, f.h, ChatWindow.InputCaret)))
    at(TextArea.of("hello").home, 2, 0)             // start: right after the "> " prompt
    at(TextArea.of("hello").home.right.right, 4, 0) // middle
    at(TextArea.of("hello"), 7, 0)                  // end
    at(TextArea.of("ab\ncd").home, 0, 1)            // after NewLine: the start of the second row
  }

  test("no caret with the sidebar's or the transcript's focus, or without `activated`") {
    val a = activeEditor(TextArea.of("hi"))
    assert(caretCells(a).nonEmpty, "no caret with the editor focused and the window activated")
    assertEquals(caretCells(a.copy(activated = false)), Vector.empty)
    assertEquals(caretCells(a.copy(focus = WindowFocus.Sidebar)), Vector.empty)
    assertEquals(caretCells(a.copy(focus = WindowFocus.Transcript)), Vector.empty)
  }

  test("caret at a wrap boundary: a dropped space keeps it at the end of the row above; just past it starts the next") {
    // regions(13, 25, 0, 3).input == Rect(1, 22, 12, 3); TextLayout.wrap("> hello world foo", 12) ==
    // Vector("> hello", "world foo") — the space right after "hello" is dropped.
    val f = CellFont.Spleen16x32
    val region = Rect(1, 22, 12, 3)
    val buffer = "hello world foo"
    def withCursor(n: Int): TextArea = (1 to (buffer.length - n)).foldLeft(TextArea.of(buffer))((a, _) => a.left)
    def caretAt(n: Int) = caretCells(activeEditor(withCursor(n)), f, 13, 25, 0, 3)
    assertEquals(caretAt(5), Vector(Draw.Rect((region.x + 7) * f.w, region.y * f.h, f.w, f.h, ChatWindow.InputCaret)))
    assertEquals(caretAt(6), Vector(Draw.Rect(region.x * f.w, (region.y + 1) * f.h, f.w, f.h, ChatWindow.InputCaret)))
  }

  test("a 6-row buffer with the cursor on row 6 shows rows 4-6, the caret on the last shown row") {
    val f = CellFont.Spleen16x32
    val region = ChatWindow.regions(80, 25).input
    val a = TextArea.of((1 to 6).map(n => s"l$n").mkString("\n"))
    val s = activeEditor(a)
    assertEquals(ChatWindow.inputLines(s, region), Vector("l4", "l5", "l6"))
    assertEquals(caretCells(s),
      Vector(Draw.Rect((region.x + 2) * f.w, (region.y + 2) * f.h, f.w, f.h, ChatWindow.InputCaret)))
  }

  property("the caret, when drawn, stays inside the input region at any size at or above the minimum") {
    forAll(layout, state, font) { case ((cols, rows, sidebar, input), s, f) =>
      val region = ChatWindow.regions(cols, rows, sidebar, input).input
      caretCells(s, f, cols, rows, sidebar, input).forall { c =>
        c.x >= region.x * f.w && c.y >= region.y * f.h &&
          c.x + c.w <= (region.x + region.w) * f.w && c.y + c.h <= (region.y + region.h) * f.h
      }
    }
  }

  // ── The link ──

  private val waiting = ChatWindowState(agent = AgentStatus.Connected, pending = Some(5L), nextId = 6L)
  private def text(id: Long, t: String) = LinkEvent.Event(ChatEvent.Text(id, t))
  private def agentLine(t: String) = ChatLine(ChatRole.Agent, t)

  test("Submit with the link down keeps the text and sends nothing") {
    val down = typed("hello").copy(agent = AgentStatus.NotEnabled)
    assertEquals(ChatWindow.handle(down, submit), (down, Vector.empty))
  }

  test("Text continues the agent line it started, Done ends the query") {
    val (a, out1) = ChatWindow.event(waiting, text(5L, "hel"))
    val (b, out2) = ChatWindow.event(a, text(5L, "lo"))
    val (c, out3) = ChatWindow.event(b, LinkEvent.Event(ChatEvent.Done(5L, 1L, 2L)))
    assertEquals(b.transcript.chatLines, Vector(agentLine("hello")))
    assertEquals(b.pending, Some(5L))
    assertEquals(c.pending, None)
    assertEquals(out1 ++ out2 ++ out3, Vector.empty)
  }

  test("Error appends an error line and ends the query") {
    val (s, _) = ChatWindow.event(waiting, LinkEvent.Event(ChatEvent.Error(5L, "boom")))
    assertEquals(s.transcript.chatLines, Vector(ChatLine(ChatRole.Error, "boom")))
    assertEquals(s.pending, None)
  }

  test("Tool and Result are tool lines, with the overlay's prefixes") {
    val (a, _) = ChatWindow.event(waiting, LinkEvent.Event(ChatEvent.Tool(5L, "swc", "code")))
    val (b, _) = ChatWindow.event(a, LinkEvent.Event(ChatEvent.Result(5L, "42")))
    assertEquals(b.transcript.chatLines, Vector(ChatLine(ChatRole.Tool, "[swc] code"), ChatLine(ChatRole.Tool, "= 42")))
  }

  test("an event for any other id is dropped: a late answer after Cancel changes nothing") {
    val (cancelled, _) = ChatWindow.handle(waiting, escape)
    val late = Seq(text(5L, "late"), LinkEvent.Event(ChatEvent.Done(5L, 0L, 0L)), LinkEvent.Event(ChatEvent.Error(5L, "e")))
    late.foreach(e => assertEquals(ChatWindow.event(cancelled, e), (cancelled, Vector.empty)))
    assertEquals(ChatWindow.event(waiting, text(4L, "other")), (waiting, Vector.empty))
  }

  test("agent text goes through Sanitize.text: escapes, DEL and C1 are dropped, newlines stay") {
    val (s, _) = ChatWindow.event(waiting, text(5L, "\u001b[31mred\u0007\n\u007f\u0085é"))
    assertEquals(s.transcript.chatLines, Vector(agentLine("[31mred\né")))
  }

  test("Malformed is one error line on one row; the query stays pending and the next line is read") {
    val (s, out) = ChatWindow.event(waiting, LinkEvent.Malformed("line too long"))
    assertEquals(s.transcript.chatLines, Vector(ChatLine(ChatRole.Error, "agent: malformed line (line too long)")))
    assertEquals(s.pending, Some(5L))
    assertEquals(out, Vector.empty)
    assertEquals(ChatWindow.event(s, text(5L, "ok"))._1.transcript.chatLines.last, agentLine("ok"))
  }

  test("Malformed(\"graph too long\") sets the status line, no transcript line, even twice") {
    val once = ChatWindow.event(waiting, LinkEvent.Malformed("graph too long"))
    assertEquals(once._1.transcript.chatLines, Vector.empty)
    assertEquals(once._1.status, Some(ChatWindow.GraphTooLargeLine))
    assertEquals(once._2, Vector.empty)
    val twice = ChatWindow.event(once._1, LinkEvent.Malformed("graph too long"))
    assertEquals(twice._1.transcript.chatLines, Vector.empty)
    assertEquals(twice._1.status, Some(ChatWindow.GraphTooLargeLine))
  }

  test("Disconnected with a query pending: not enabled, an error line, nothing pending") {
    val (s, out) = ChatWindow.event(waiting.copy(queryBytes = 9L), LinkEvent.Disconnected)
    assertEquals(s.agent, AgentStatus.NotEnabled)
    assertEquals(s.pending, None)
    assertEquals(s.queryBytes, 0L)
    assertEquals(s.transcript.chatLines, Vector(ChatLine(ChatRole.Error, ChatWindow.DisconnectedLine)))
    assertEquals(out, Vector.empty)
  }

  test("Disconnected with nothing pending: not enabled, no error line") {
    val (s, _) = ChatWindow.event(ChatWindowState(agent = AgentStatus.Connected), LinkEvent.Disconnected)
    assertEquals(s.agent, AgentStatus.NotEnabled)
    assertEquals(s.transcript.chatLines, Vector.empty)
  }

  test("connected: the sidebar flips, a new query goes through") {
    val s = ChatWindow.connected(typed("again").copy(agent = AgentStatus.NotEnabled))._1
    assertEquals(s.agent, AgentStatus.Connected)
    assertEquals(ChatWindow.handle(ChatWindow.event(s, opened("s-1"))._1, submit)._2,
      Vector(AgentRequest.Query(0L, "again", Some(SessionId("s-1")))))
  }

  // ── Sessions ──

  private val JoinId = ChatWindow.JoinId
  private val s1 = SessionId("s-1")
  private def opened(id: String) = LinkEvent.Opened(JoinId, SessionId(id))
  private def attachedDone(id: SessionId) = LinkEvent.Event(ChatEvent.Done(JoinId, 0L, 0L, Some(id)))
  private val inSession = ChatWindowState(agent = AgentStatus.Connected, session = Some(s1), pending = Some(5L), nextId = 6L)

  test("first connect: hello, then open; the reply sets the session and every later request names it") {
    val (up, lines) = ChatWindow.connected(typed("hi").copy(agent = AgentStatus.NotEnabled))
    assertEquals(lines, Vector(AgentRequest.Hello(2, List("graph-delta")), AgentRequest.Open(JoinId), AgentRequest.Connectors(ChatWindow.ConnectorsId), AgentRequest.Sessions(ChatWindow.SessionsId)))
    assert(up.joining)
    val (ready, flushed) = ChatWindow.event(up, opened("s-1"))
    assertEquals(flushed, Vector.empty)
    assertEquals((ready.session, ready.joining), (Some(s1), false))
    val (sent, query) = ChatWindow.handle(ready, submit)
    assertEquals(query, Vector(AgentRequest.Query(0L, "hi", Some(s1))))
    assertEquals(ChatWindow.handle(sent, WindowInput.Key(WidgetInput.Cancel))._2, Vector(AgentRequest.Cancel(0L, Some(s1))))
  }

  test("after Disconnected the held id is attached; done for the join ends it, session kept") {
    val down = ChatWindow.event(inSession, LinkEvent.Disconnected)._1
    assertEquals(down.session, Some(s1))
    val (up, lines) = ChatWindow.connected(down)
    assertEquals(lines, Vector(AgentRequest.Hello(2, List("graph-delta")), AgentRequest.Attach(JoinId, s1), AgentRequest.Connectors(ChatWindow.ConnectorsId), AgentRequest.Sessions(ChatWindow.SessionsId)))
    val (ready, out) = ChatWindow.event(up, attachedDone(s1))
    assertEquals((ready.session, ready.joining, out), (Some(s1), false, Vector.empty))
    assertEquals(ready.transcript.chatLines.count(_.role == ChatRole.Error), 1) // the Disconnected line, no other
  }

  test("attach refused: one Error line, a new open, the new id replaces the held one") {
    val up = ChatWindow.connected(ChatWindowState(session = Some(s1)))._1
    val refusal = LinkEvent.Event(ChatEvent.Error(JoinId, "no session: s-1", Some(s1)))
    val (again, lines) = ChatWindow.event(up, refusal)
    assertEquals(lines, Vector(AgentRequest.Open(JoinId)))
    assertEquals(again.transcript.chatLines, Vector(ChatLine(ChatRole.Error, "session: no session: s-1")))
    assertEquals((again.session, again.joining), (None, true))
    assertEquals(ChatWindow.event(again, opened("s-2"))._1.session, Some(SessionId("s-2")))
  }

  test("open refused: one Error line, no retry; the window stays on the connection's default session") {
    val up = ChatWindow.connected(typed("hi"))._1
    val (s, out) = ChatWindow.event(up, LinkEvent.Event(ChatEvent.Error(JoinId, "session limit")))
    assertEquals(out, Vector.empty)
    assertEquals(s.transcript.chatLines, Vector(ChatLine(ChatRole.Error, "session: session limit")))
    assertEquals((s.session, s.joining), (None, false))
    assertEquals(ChatWindow.handle(s, submit)._2, Vector(AgentRequest.Query(0L, "hi")))
  }

  test("a query typed before the reply is held, written once with the session, and a second is refused") {
    val up = ChatWindow.connected(typed("first"))._1
    val (held, none) = ChatWindow.handle(up, submit)
    assertEquals(none, Vector.empty)
    assertEquals(held.pending, Some(0L))
    assertEquals(held.transcript.chatLines, Vector(ChatLine(ChatRole.User, "first")))
    val second = held.copy(input = TextArea.of("second"))
    assertEquals(ChatWindow.handle(second, submit), (second, Vector.empty))
    val (ready, flushed) = ChatWindow.event(held, opened("s-1"))
    assertEquals(flushed, Vector(AgentRequest.Query(0L, "first", Some(s1))))
    assertEquals(ready.held, None)
  }

  test("Escape takes a held query back with nothing on the wire; Disconnected forgets it") {
    val held = ChatWindow.handle(ChatWindow.connected(typed("first"))._1, submit)._1
    val (cancelled, out) = ChatWindow.handle(held, WindowInput.Key(WidgetInput.Cancel))
    assertEquals(out, Vector.empty)
    assertEquals((cancelled.pending, cancelled.held), (None, None))
    assertEquals(ChatWindow.event(cancelled, opened("s-1"))._2, Vector.empty)
    val gone = ChatWindow.event(held, LinkEvent.Disconnected)._1
    assertEquals((gone.pending, gone.held, gone.joining), (None, None, false))
  }

  test("an intent before the reply stays off the wire: it would name no session") {
    val up = ChatWindow.event(ChatWindow.connected(threeLines)._1, LinkEvent.Hello(2, List("bookmark")))._1
    val (s, out) = ChatWindow.dispatch(up, UiIntent.Bookmark(Set(id(up, 0))))
    assertEquals(out, Vector.empty)
    assertEquals(s.status, Some(ChatWindow.NoSessionYet))
  }

  test("a foreign-session event is dropped and counted, each id kept once; the query stays pending") {
    val foreign = SessionId("s-9")
    val (a, out) = ChatWindow.event(inSession, LinkEvent.Event(ChatEvent.Text(5L, "x", Some(foreign))))
    val b = ChatWindow.event(a, LinkEvent.Event(ChatEvent.Done(5L, 0L, 0L, Some(foreign))))._1
    assertEquals(out, Vector.empty)
    assertEquals(b.transcript.chatLines, Vector.empty)
    assertEquals((b.pending, b.foreign, b.foreignDropped), (Some(5L), Set("s-9"), 2L))
    assertEquals(ChatWindow.event(inSession, LinkEvent.Event(ChatEvent.Text(5L, "mine", Some(s1))))._1.transcript.chatLines,
      Vector(agentLine("mine")))
  }

  test("an event naming no session is the connection's own: shown, not foreign") {
    val (s, _) = ChatWindow.event(inSession, LinkEvent.Event(ChatEvent.Error(5L, "undecodable")))
    assertEquals(s.transcript.chatLines, Vector(ChatLine(ChatRole.Error, "undecodable")))
    assertEquals(s.foreignDropped, 0L)
  }

  test("the foreign ids are bounded and sanitised for the log; the count goes on") {
    val many = (0 until 200).foldLeft(inSession) { (s, i) =>
      ChatWindow.event(s, LinkEvent.Event(ChatEvent.Text(5L, "x", Some(SessionId(s"x-$i")))))._1
    }
    assertEquals((many.foreign.size, many.foreignDropped), (ChatWindow.MaxForeignIds, 200L))
    val odd = ChatWindow.event(inSession, LinkEvent.Event(ChatEvent.Text(5L, "x", Some(SessionId("a\u001b\nb" + "c" * 100)))))._1
    assertEquals(odd.foreign, Set("a b" + "c" * 60))
  }

  test("the session gone under a live link: the query's error shows, and a new one is opened") {
    val gone = LinkEvent.Event(ChatEvent.Error(5L, "no session: s-1", Some(s1)))
    val (s, out) = ChatWindow.event(inSession, gone)
    assertEquals(out, Vector(AgentRequest.Open(JoinId)))
    assertEquals(s.transcript.chatLines, Vector(ChatLine(ChatRole.Error, "no session: s-1")))
    assertEquals((s.session, s.joining, s.pending), (None, true, None))
  }

  test("an opened that answers nothing changes nothing") {
    assertEquals(ChatWindow.event(inSession, opened("s-2")), (inSession, Vector.empty))
    val up = ChatWindow.connected(ChatWindowState.empty)._1
    assertEquals(ChatWindow.event(up, LinkEvent.Opened(3L, SessionId("s-2"))), (up, Vector.empty))
  }

  test("the output cap's Cancel and the graph words name the session") {
    val full = inSession.copy(queryBytes = ChatWindow.MaxQueryBytes)
    assertEquals(ChatWindow.event(full, text(5L, "x"))._2, Vector(AgentRequest.Cancel(5L, Some(s1))))
    val v2 = threeLines.copy(session = Some(s1), nextId = 4L, features = Set("bookmark", "promote"))
    val line = id(v2, 0)
    assertEquals(ChatWindow.dispatch(v2, UiIntent.Promote(Set(line), PromoteAs.Skill))._2,
      Vector(AgentRequest.Bookmark("bookmark-1", List(7L), Some(s1)), AgentRequest.Promote(4L, "bookmark-1", "skill", Some(s1))))
  }

  test("the per-query cap: at 1 MiB exactly nothing happens, one byte over cancels; later events for the id are dropped") {
    val chunk = "x" * ChatWindow.MaxEventBytes
    val full = (1 to 16).foldLeft(waiting)((s, _) => ChatWindow.event(s, text(5L, chunk))._1)
    assertEquals(full.queryBytes, ChatWindow.MaxQueryBytes)
    assertEquals(full.pending, Some(5L))
    val (over, out) = ChatWindow.event(full, text(5L, "y"))
    assertEquals(out, Vector(AgentRequest.Cancel(5L)))
    assertEquals(over.pending, None)
    assertEquals(over.transcript.chatLines.last, ChatLine(ChatRole.Error, ChatWindow.OutputLimitLine))
    assert(!over.transcript.chatLines.exists(_.text.contains("y")))
    assertEquals(ChatWindow.event(over, text(5L, "z")), (over, Vector.empty))
  }

  test("a new query starts its own count") {
    val (a, _) = ChatWindow.event(waiting, text(5L, "abc"))
    assertEquals(a.queryBytes, 3L)
    val (b, _) = ChatWindow.event(a, LinkEvent.Event(ChatEvent.Done(5L, 0L, 0L)))
    assertEquals(ChatWindow.handle(b.copy(input = TextArea.of("q")), submit)._1.queryBytes, 0L)
  }

  test("the per-event cap: text past 64 KiB is cut, by UTF-8 bytes, never inside a surrogate pair") {
    val (s, _) = ChatWindow.event(waiting, text(5L, "\uD83D\uDE00" * ChatWindow.MaxEventBytes))
    val kept = s.transcript.chatLines.head.text
    assertEquals(kept.getBytes("UTF-8").length, ChatWindow.MaxEventBytes)
    assertEquals(kept.length % 2, 0)
    assertEquals(s.queryBytes, ChatWindow.MaxEventBytes.toLong)
  }

  test("control characters count against the query cap though they are not shown") {
    val (s, _) = ChatWindow.event(waiting, text(5L, "\u0001" * 10))
    assertEquals(s.queryBytes, 10L)
    assertEquals(s.transcript.chatLines, Vector(agentLine("")))
  }

  test("the transcript keeps the last 2 000 lines") {
    val many = ChatWindowState(transcript = Transcript.of(Vector.tabulate(ChatWindow.MaxLines)(i => ChatLine(ChatRole.User, s"l$i"))),
      agent = AgentStatus.Connected, input = TextArea.of("new"))
    val (s, _) = ChatWindow.handle(many, submit)
    assertEquals(s.transcript.chatLines.length, ChatWindow.MaxLines)
    assertEquals(s.transcript.chatLines.head.text, "l1")
    assertEquals(s.transcript.chatLines.last.text, "new")
  }

  test("the transcript keeps the last 1 MiB, oldest dropped, whatever the line count") {
    val line = "x" * (256 * 1024)
    val big = ChatWindowState(transcript = Transcript.of(Vector.tabulate(4)(i => ChatLine(ChatRole.Tool, s"$i" + line.drop(1)))),
      agent = AgentStatus.Connected, pending = Some(1L))
    assertEquals(big.transcript.chatLines.map(_.text.length).sum, ChatWindow.MaxTranscriptBytes)
    val (s, _) = ChatWindow.event(big, LinkEvent.Event(ChatEvent.Result(1L, "r")))
    assertEquals(s.transcript.chatLines.map(_.text.head), Vector('1', '2', '3', '='))
  }

  property("every fold keeps both transcript caps and never throws") {
    val ev: Gen[LinkEvent] = Gen.oneOf(
      Gen.choose(1, 70000).map(n => text(5L, "x" * n)),
      Gen.const(LinkEvent.Event(ChatEvent.Result(5L, "r"))),
      Gen.const(LinkEvent.Malformed("m")))
    forAll(Gen.listOfN(40, ev)) { events =>
      val end = events.foldLeft(waiting)((s, e) => ChatWindow.event(s, e)._1)
      end.transcript.chatLines.length <= ChatWindow.MaxLines &&
        end.transcript.chatLines.map(_.text.getBytes("UTF-8").length.toLong).sum <= ChatWindow.MaxTranscriptBytes
    }
  }

  private def texts(s: ChatWindowState, f: CellFont): Vector[Draw.Text] =
    ChatWindow.draws(s, f, 80, 25).collect { case t: Draw.Text => t }

  test("with the link down the transcript region's last row holds the fixed line, in its own colour") {
    val f = CellFont.Spleen16x32
    val notice = texts(ChatWindowState.empty, f).filter(_.style.fg == ChatWindow.NotEnabledText)
    assertEquals(notice.map(t => (t.s, t.x / f.w, t.y / f.h)), Vector(("Agentic workflow is not enabled", 19, 20)))
    Seq(ChatRole.User, ChatRole.Agent, ChatRole.Error, ChatRole.Tool).foreach(r =>
      assertNotEquals(ChatWindow.NotEnabledText, ChatLayout.colour(r)))
  }

  test("the line keeps the history above it, and is gone once connected") {
    val f = CellFont.Spleen16x32
    val s = ChatWindowState(transcript = Transcript.of(Vector(agentLine("old"))))
    val agent = texts(s, f).filter(_.style.fg == ChatLayout.colour(ChatRole.Agent))
    assertEquals(agent.map(t => (t.s, t.y / f.h)), Vector(("old", 19)))
    assert(!texts(ChatWindow.connected(s)._1, f).exists(_.style.fg == ChatWindow.NotEnabledText))
  }

  test("the line wraps in a narrow transcript region") {
    val f = CellFont.Spleen8x16
    val ds = ChatWindow.draws(ChatWindowState.empty, f, 39, 12, 18, 3)
      .collect { case t: Draw.Text if t.style.fg == ChatWindow.NotEnabledText => t }
    assertEquals(ds.map(_.s).mkString(" "), "Agentic workflow is not enabled")
    assert(ds.length > 1, ds)
  }

  // ── Selection, the focus ring, the `hello` gate, the context menu ──

  private def press(s: ChatWindowState, k: WidgetInput): ChatWindowState = ChatWindow.handle(s, WindowInput.Key(k))._1
  private val threeLines =
    val t = Transcript.of(Vector(ChatLine(ChatRole.User, "q"), agentLine("a"), ChatLine(ChatRole.Tool, "t")))
    ChatWindowState(agent = AgentStatus.Connected, transcript = t, nodeIds = t.lines.map(_.id).zip(List(7L, 8L, 9L)).toMap)
  private def focused(s: ChatWindowState): ChatWindowState =
    ChatWindow.handle(ChatWindow.handle(s, WindowInput.FocusNext)._1, WindowInput.FocusNext)._1
  private def id(s: ChatWindowState, i: Int): LineId = s.transcript.lines(i).id

  test("Tab cycles editor → sidebar → transcript → editor") {
    val a = ChatWindow.handle(ChatWindowState.empty, WindowInput.FocusNext)._1
    assertEquals(ChatWindowState.empty.focus, WindowFocus.Editor)
    assertEquals(a.focus, WindowFocus.Sidebar)
    assertEquals(focused(ChatWindowState.empty).focus, WindowFocus.Transcript)
    assertEquals(ChatWindow.handle(focused(ChatWindowState.empty), WindowInput.FocusNext)._1.focus, WindowFocus.Editor)
  }

  test("Shift+Tab is Tab's inverse from every focus: transcript → sidebar in one step") {
    for f <- WindowFocus.values do
      val s = ChatWindowState.empty.copy(focus = f)
      val there = ChatWindow.handle(s, WindowInput.FocusNext)._1
      assertEquals(ChatWindow.handle(there, WindowInput.FocusPrev), (s, Vector.empty))
      val back = ChatWindow.handle(s, WindowInput.FocusPrev)._1
      assertEquals(ChatWindow.handle(back, WindowInput.FocusNext)._1, s)
      assertEquals((f.next.prev, f.prev.next), (f, f))
    assertEquals(ChatWindow.handle(focused(ChatWindowState.empty), WindowInput.FocusPrev)._1.focus, WindowFocus.Sidebar)
    assertEquals(ChatWindow.handle(ChatWindowState.empty, WindowInput.FocusPrev)._1.focus, WindowFocus.Transcript)
  }

  test("keys edit the input with the editor focused, never with the transcript's or the sidebar's") {
    val side = ChatWindow.handle(ChatWindowState.empty, WindowInput.FocusNext)._1
    assertEquals(press(side, WidgetInput.Character('x')).input.text, "")
    assertEquals(press(ChatWindowState.empty, WidgetInput.Character('x')).input.text, "x")
    val t = focused(ChatWindowState.empty)
    assertEquals(press(t, WidgetInput.Character('x')).input.text, "")
    assertEquals(ChatWindow.handle(t.copy(input = TextArea.of("ab"), agent = AgentStatus.Connected), WindowInput.Key(WidgetInput.Submit))._2, Vector.empty)
    assertEquals(ChatWindow.handle(t, WindowInput.NewLine)._1.input.text, "")
  }

  test("Up/Down select one line: the newest first, clamped at both ends; outside the transcript focus they do nothing") {
    val s0 = focused(threeLines)
    val s1 = press(s0, WidgetInput.Down)
    assertEquals(s1.selected, Set(id(s0, 2)))
    val s2 = press(s1, WidgetInput.Up)
    assertEquals(s2.selected, Set(id(s0, 1)))
    val top = press(press(s2, WidgetInput.Up), WidgetInput.Up)
    assertEquals(top.selected, Set(id(s0, 0)))
    assertEquals(press(top, WidgetInput.Down).selected, Set(id(s0, 1)))
    assertEquals(press(threeLines, WidgetInput.Down).selected, Set.empty[LineId])
    assertEquals(ChatWindow.handle(threeLines, WindowInput.Extend(down = true))._1.selected, Set.empty[LineId])
  }

  test("Shift+Up/Down extend from the anchor, in both directions; a plain move collapses") {
    val s0 = press(focused(threeLines), WidgetInput.Down)
    val two = ChatWindow.handle(s0, WindowInput.Extend(down = false))._1
    assertEquals(two.selected, Set(id(s0, 1), id(s0, 2)))
    val three = ChatWindow.handle(two, WindowInput.Extend(down = false))._1
    assertEquals(three.selected, Set(id(s0, 0), id(s0, 1), id(s0, 2)))
    val back = ChatWindow.handle(three, WindowInput.Extend(down = true))._1
    assertEquals(back.selected, Set(id(s0, 1), id(s0, 2)))
    assertEquals(press(back, WidgetInput.Up).selected, Set(id(s0, 0)))
  }

  test("b emits Bookmark with the selected ids, nothing without a selection, and leaves the editor alone") {
    val s0 = focused(threeLines)
    assertEquals(ChatWindow.handle(s0, WindowInput.Key(WidgetInput.Character('b')))._2, Vector.empty)
    val sel = ChatWindow.handle(press(s0, WidgetInput.Down), WindowInput.Extend(down = false))._1
    val (s, out) = ChatWindow.handle(sel, WindowInput.Key(WidgetInput.Character('b')))
    assertEquals(out, Vector(UiIntent.Bookmark(Set(id(s0, 1), id(s0, 2)))))
    assertEquals(s.input.text, "")
  }

  test("the selection survives a new agent line and streamed text; the cap takes a dropped line out of it") {
    val sel = press(press(focused(threeLines), WidgetInput.Down), WidgetInput.Up)
    val waiting = sel.copy(pending = Some(1L), nextId = 2L)
    val a = ChatWindow.event(waiting, text(1L, "new"))._1
    val b = ChatWindow.event(a, text(1L, " more"))._1
    assertEquals(b.selected, sel.selected)
    assertEquals(b.transcript.lines.take(3).map(_.id), sel.transcript.lines.map(_.id))
    val capped = ChatWindow.keepLast(b, 1)
    assertEquals(capped.selected, Set.empty[LineId])
    assertEquals(capped.cursor, None)
  }

  test("without hello: Bookmark is the status line, in its colour, and sends nothing; the next key clears it") {
    val ids = Set(id(threeLines, 0))
    val (s, out) = ChatWindow.dispatch(threeLines, UiIntent.Bookmark(ids))
    assertEquals(out, Vector.empty)
    assertEquals(s.status, Some(ChatWindow.NoGraphBookmark))
    val f = CellFont.Spleen8x16
    val shown = ChatWindow.draws(s, f, 80, 20).collect { case t: Draw.Text if t.style.fg == ChatWindow.StatusText => t }
    assertEquals(shown.map(t => (t.s, t.y / f.h)), Vector((ChatWindow.NoGraphBookmark, 15)))
    assertEquals(press(s, WidgetInput.Left).status, None)
  }

  test("a hello that offers bookmark enables the wire; link up sends hello and a reconnect forgets the features") {
    val (up, hello) = ChatWindow.connected(threeLines)
    assertEquals(hello.head, AgentRequest.Hello(2, List("graph-delta")))
    val v2 = ChatWindow.event(ChatWindow.event(up, LinkEvent.Hello(2, List("graph", "bookmark")))._1, opened("s-1"))._1
    val line = id(up, 2)
    val (s, out) = ChatWindow.dispatch(v2, UiIntent.Bookmark(Set(line, id(up, 0))))
    assertEquals(out, Vector(AgentRequest.Bookmark("bookmark-1", List(7L, 9L), Some(s1))))
    assertEquals(ChatWindow.dispatch(s, UiIntent.Bookmark(Set(line)))._2, Vector(AgentRequest.Bookmark("bookmark-2", List(9L), Some(s1))))
    assertEquals(ChatWindow.event(v2, LinkEvent.Disconnected)._1.features, Set.empty[String])
    assertEquals(ChatWindow.connected(v2)._1.features, Set.empty[String])
  }

  test("a hello without bookmark, or of v1, enables nothing") {
    val other = ChatWindow.event(threeLines, LinkEvent.Hello(2, List("graph")))._1
    assertEquals(ChatWindow.dispatch(other, UiIntent.Bookmark(Set(id(other, 0))))._2, Vector.empty)
    val v1 = ChatWindow.event(threeLines, LinkEvent.Hello(1, List("bookmark")))._1
    assertEquals(ChatWindow.dispatch(v1, UiIntent.Bookmark(Set(id(v1, 0))))._2, Vector.empty)
  }

  test("promote: bookmark then promote on the wire, its id answered on the status line; refused without the feature") {
    val v2 = ChatWindow.event(threeLines.copy(nextId = 4L), LinkEvent.Hello(2, List("bookmark", "promote")))._1
    val ids = Set(id(v2, 1))
    val (s, out) = ChatWindow.dispatch(v2, UiIntent.Promote(ids, PromoteAs.Skill))
    assertEquals(out, Vector(AgentRequest.Bookmark("bookmark-1", List(8L)), AgentRequest.Promote(4L, "bookmark-1", "skill")))
    assertEquals(s.nextId, 5L)
    assertEquals(ChatWindow.event(s, LinkEvent.Event(ChatEvent.Done(4L, 0L, 0L)))._1.status, Some("promote: done"))
    val failed = ChatWindow.event(s, LinkEvent.Event(ChatEvent.Error(4L, "promote: \u001bNoSuchBookmark")))._1
    assertEquals(failed.status, Some("promote: NoSuchBookmark"))
    assertEquals(failed.promoting, None)
    val noFeature = ChatWindow.event(threeLines, LinkEvent.Hello(2, List("bookmark")))._1
    val (r, none) = ChatWindow.dispatch(noFeature, UiIntent.Promote(ids, PromoteAs.Fragment))
    assertEquals(none, Vector.empty)
    assertEquals(r.status, Some(ChatWindow.NoGraphPromote))
  }

  private val grid = (80, 20)
  /** Bottom-anchored in a connected window: `threeLines` sits on rows 13, 14, 15 of the transcript at column 19+. */
  private def rightClick(s: ChatWindowState, row: Int) = ChatWindow.pointer(s, WindowPointer.RightPress(30, row), grid._1, grid._2)._1

  test("a right press on a line opens its menu; on anything else it opens none") {
    val s = rightClick(threeLines, 14)
    assertEquals(s.menu.map(_.line), Some(id(threeLines, 1)))
    assertEquals(rightClick(threeLines, 2).menu, None)
    assertEquals(ChatWindow.pointer(threeLines, WindowPointer.RightPress(3, 14), grid._1, grid._2)._1.menu, None)
    assertEquals(rightClick(s, 2).menu, None)
  }

  test("each menu item, by the pointer: the clicked line alone, or the selection that holds it") {
    val open = rightClick(threeLines, 14)
    val r = ChatWindow.menuRect(open.menu.get, grid._1, grid._2)
    def click(s: ChatWindowState, i: Int) = ChatWindow.pointer(s, WindowPointer.LeftPress(r.x, r.y + i), grid._1, grid._2)
    val line = id(threeLines, 1)
    assertEquals(click(open, 0)._2, Vector(UiIntent.Bookmark(Set(line))))
    assertEquals(click(open, 1)._2, Vector(UiIntent.Promote(Set(line), PromoteAs.Fragment)))
    assertEquals(click(open, 2)._2, Vector(UiIntent.Promote(Set(line), PromoteAs.Skill)))
    assertEquals(click(open, 0)._1.menu, None)
    val both = Set(line, id(threeLines, 2))
    assertEquals(click(open.copy(selected = both), 0)._2, Vector(UiIntent.Bookmark(both)))
    assertEquals(click(open.copy(selected = Set(id(threeLines, 0))), 0)._2, Vector(UiIntent.Bookmark(Set(line))))
    val away = ChatWindow.pointer(open, WindowPointer.LeftPress(0, 0), grid._1, grid._2)
    assertEquals((away._1.menu, away._2), (None, Vector.empty))
  }

  test("the menu by keys and motion: hover moves and clamps, Return chooses, Escape closes without cancelling") {
    val open = rightClick(threeLines.copy(pending = Some(1L), nextId = 2L), 14)
    val down = press(press(press(open, WidgetInput.Down), WidgetInput.Down), WidgetInput.Down)
    assertEquals(down.menu.map(_.hover), Some(2))
    assertEquals(ChatWindow.handle(down, WindowInput.Key(WidgetInput.Submit))._2, Vector(UiIntent.Promote(Set(id(open, 1)), PromoteAs.Skill)))
    val (closed, out) = ChatWindow.handle(open, WindowInput.Key(WidgetInput.Cancel))
    assertEquals((closed.menu, closed.pending, out), (None, Some(1L), Vector.empty))
    val r = ChatWindow.menuRect(open.menu.get, grid._1, grid._2)
    assertEquals(ChatWindow.pointer(open, WindowPointer.Move(r.x, r.y + 1), grid._1, grid._2)._1.menu.map(_.hover), Some(1))
  }

  test("the menu draws its items over everything, last, and fits the grid near a corner") {
    val f = CellFont.Spleen8x16
    val s = ChatWindow.pointer(threeLines, WindowPointer.RightPress(79, 15), grid._1, grid._2)._1
    val ds = ChatWindow.draws(s, f, grid._1, grid._2)
    assertEquals(ds.collect { case t: Draw.Text if t.style.fg == ChatWindow.MenuText => t.s.trim }, ChatWindow.MenuItems)
    assert(ds.last match { case t: Draw.Text => t.style.fg == ChatWindow.MenuText; case _ => false })
    assert(ds.forall(inside(_, grid._1 * f.w, grid._2 * f.h, f)))
  }

  test("selected rows get the selection background, exactly them, on the rows the lines hold") {
    val f = CellFont.Spleen8x16
    val s = press(focused(threeLines), WidgetInput.Down)
    val rects = ChatWindow.draws(s, f, 80, 20).collect { case r: Draw.Rect if r.colour == ChatWindow.SelectedBackground => r }
    assertEquals(rects.map(r => (r.x / f.w, r.y / f.h, r.w / f.w, r.h / f.h)), Vector((19, 15, 61, 1)))
  }

  test("the cursor scrolls itself into view") {
    val f = CellFont.Spleen8x16
    val many = ChatWindowState(agent = AgentStatus.Connected,
      transcript = Transcript.of(Vector.tabulate(100)(i => ChatLine(ChatRole.User, s"l$i"))))
    val first = (1 to 99).foldLeft(press(focused(many), WidgetInput.Down))((s, _) => press(s, WidgetInput.Up))
    assertEquals(first.selected, Set(id(many, 0)))
    val shown = ChatWindow.draws(first, f, 80, 20).collect { case t: Draw.Text if t.style.fg == ChatLayout.colour(ChatRole.User) => t.s }
    assertEquals(shown.head, "l0")
  }

  property("selection, status and an open menu keep every draw on the grid at any size") {
    forAll(Gen.choose(0, 60), Gen.choose(0, 15), state, Gen.choose(0, 80), Gen.choose(0, 30), Gen.choose(0, 2)) {
      (cols, rows, s, col, row, hover) =>
        val ids = s.transcript.lines.map(_.id)
        val decorated = s.copy(selected = ids.toSet, cursor = ids.headOption, status = Some("status line"),
          menu = ids.headOption.map(LineMenu(_, col, row, hover)))
        ChatWindow.draws(decorated, CellFont.Spleen16x32, cols, rows)
          .forall(inside(_, cols * 16, rows * 32, CellFont.Spleen16x32))
    }
  }

  // ── The sidebar tree in the window ──

  private val anthropic = ConnectorItem("anthropic", "claude-code", None, false)
  private val fake = ConnectorItem("fake", "api-key", Some("ab12cd"), true, ConnectorUsage(12L, 34L))
  private def listed(s: ChatWindowState) =
    ChatWindow.event(s, LinkEvent.Event(ChatEvent.Connectors(ChatWindow.ConnectorsId, List(anthropic, fake))))._1
  private val live = listed(ChatWindowState(agent = AgentStatus.Connected, session = Some(s1)))
  private def key(s: ChatWindowState, k: WidgetInput*) = k.foldLeft(s)((a, x) => press(a, x))
  private def onSidebar(s: ChatWindowState) = ChatWindow.handle(s, WindowInput.FocusNext)._1
  private def sidebarText(s: ChatWindowState): Vector[String] =
    ChatWindow.draws(s, CellFont.Spleen16x32, 80, 25).collect { case t: Draw.Text if t.x == 0 => t.s }
  private def connectAnswer(s: ChatWindowState) =
    ChatWindow.event(s, LinkEvent.Event(ChatEvent.Done(ChatWindow.ConnectId, 0L, 0L, Some(s1))))
  private def statsDraws(s: ChatWindowState) =
    ChatWindow.draws(s, CellFont.Spleen8x16, 80, 25).collect { case t: Draw.Text if t.style.fg == ChatWindow.StatsText => t.s }

  test("Tab, Down, Down, Return: Connect for the second connector in the session, the stats pane") {
    val at = key(onSidebar(live), WidgetInput.Down, WidgetInput.Down)
    val (s, out) = ChatWindow.handle(at, WindowInput.Key(WidgetInput.Submit))
    assertEquals(out, Vector(AgentRequest.Connect(ChatWindow.ConnectId, "fake", Some(s1))))
    assertEquals(s.pane, ChatPane.ConnectorStats("fake"))
    assertEquals(statsDraws(s), Vector("connector: fake", "mode: api-key", "available: yes", "fingerprint: ab12cd", "active: no",
      "tokens used: 12 prompt, 34 completion"))
    assertEquals(ChatWindow.lineAt(s, 30, 5, 80, 25), None)
  }

  test("Home/End in the sidebar jump to the first/last row; in the editor they stay the TextArea's") {
    def cursorRow(s: ChatWindowState) = SidebarTree.rows(s.tree, 40).indexWhere(_.cursor)
    val rows = SidebarTree.rows(live.tree, 40).length
    val mid = key(onSidebar(live), WidgetInput.Down, WidgetInput.Down)
    assertEquals(cursorRow(mid), 2)
    val end = press(mid, WidgetInput.End)
    assertEquals((cursorRow(end), SidebarTree.node(end.tree)), (rows - 1, SidebarTree.Node.Status(false)))
    assertEquals(press(end, WidgetInput.End), end)
    val home = press(end, WidgetInput.Home)
    assertEquals((cursorRow(home), SidebarTree.node(home.tree)), (0, SidebarTree.Node.Connectors(true)))
    assertEquals(press(home, WidgetInput.Home), home)
    assertEquals((home.input, home.focus, home.pane), (mid.input, WindowFocus.Sidebar, mid.pane))
    // Home, Return folds the Connectors root.
    assertEquals(SidebarTree.node(key(mid, WidgetInput.Home, WidgetInput.Submit).tree), SidebarTree.Node.Connectors(false))
    // The editor: the cursor's line, the tree untouched.
    val typed = live.copy(input = TextArea.of("ab"))
    val atStart = press(typed, WidgetInput.Home)
    assertEquals(atStart.input, typed.input.handle(WidgetInput.Home))
    assertEquals(press(atStart, WidgetInput.Character('x')).input.text, "xab")
    assertEquals(press(press(atStart, WidgetInput.End), WidgetInput.Character('x')).input.text, "abx")
    assertEquals(atStart.tree, typed.tree)
    // The transcript: neither key moves the tree or the editor.
    val t = focused(typed)
    assertEquals(key(t, WidgetInput.Home, WidgetInput.End).copy(status = None), t.copy(status = None))
  }

  test("a left press on a connector's row is the same Connect; on a header it folds; off the rows nothing") {
    val top = ChatWindow.sidebarLines(live).length
    val (s, out) = ChatWindow.pointer(live, WindowPointer.LeftPress(2, top + 2), 80, 25)
    assertEquals(out, Vector(AgentRequest.Connect(ChatWindow.ConnectId, "fake", Some(s1))))
    assertEquals(s.pane, ChatPane.ConnectorStats("fake"))
    val folded = ChatWindow.pointer(live, WindowPointer.LeftPress(2, top), 80, 25)._1
    assertEquals(SidebarTree.rows(folded.tree, 18).map(_.text), Vector("▸ Connectors", "▾ Conversations", "  (new)", "▾ Agents", "▸ Status"))
    assertEquals(ChatWindow.pointer(live, WindowPointer.LeftPress(2, 24), 80, 25), (live, Vector.empty))
    assertEquals(ChatWindow.pointer(live, WindowPointer.LeftPress(40, top), 80, 25), (live, Vector.empty))
  }

  test("done after connect marks the active connector and asks for the counts again; the query's usage counts on it") {
    val asked = ChatWindow.handle(key(onSidebar(live), WidgetInput.Down, WidgetInput.Down), WindowInput.Key(WidgetInput.Submit))._1
    val (s, out) = connectAnswer(asked)
    assertEquals(out, Vector(AgentRequest.Connectors(ChatWindow.ConnectorsId)))
    assertEquals((s.model, s.connecting), (Some("fake"), None))
    assertEquals(SidebarTree.rows(s.tree, 40).filter(_.active).map(_.text), Vector("  + fake ab12cd", "  (new)"))
    assert(statsDraws(s).contains("active: yes"))
    assert(sidebarText(s).contains("model: fake"))
    val counted = ChatWindow.event(s.copy(pending = Some(1L)), LinkEvent.Event(ChatEvent.Done(1L, 1L, 2L, Some(s1))))._1
    assert(statsDraws(counted).contains("tokens used: 13 prompt, 36 completion"))
  }

  test("Connect during the join stays off the wire; tokens left only when the harness reports them") {
    val (s, out) = ChatWindow.handle(key(onSidebar(live.copy(joining = true)), WidgetInput.Down), WindowInput.Key(WidgetInput.Submit))
    assertEquals(out, Vector.empty)
    assertEquals(s.status, Some(ChatWindow.NoSessionYet))
    val left = listed(live).copy(connectors = Vector(fake.copy(usage = ConnectorUsage(1L, 2L, Some(77L)))))
    assert(ChatWindow.statsLines(left, "fake").contains("tokens left: 77"))
    assert(!ChatWindow.statsLines(live, "fake").exists(_.startsWith("tokens left")))
  }

  test("error login-needed: the sidebar's status line, wrapped, in its colour, drawn without a ?; the next done clears it") {
    val waiting = live.copy(pending = Some(1L), nextId = 2L)
    val (s, _) = ChatWindow.event(waiting, LinkEvent.Event(ChatEvent.Error(1L, "anthropic: not available", Some(s1), Some("login-needed"))))
    assert(s.loginNeeded)
    val f = CellFont.Spleen16x32
    val line = ChatWindow.draws(s, f, 80, 25).collect { case t: Draw.Text if t.x == 0 && t.style.fg == ChatWindow.StatusText => t.s }
    assertEquals(line.mkString(" "), "claude login needed - run `claude` in a terminal")
    assert(line.forall(_.length <= 18), line)
    assertEquals(s.transcript.chatLines.last, ChatLine(ChatRole.Error, ModelFailure.LoginNeededLine))
    val cleared = ChatWindow.event(s.copy(pending = Some(2L)), LinkEvent.Event(ChatEvent.Done(2L, 0L, 0L, Some(s1))))._1
    assert(!cleared.loginNeeded)
    val other = ChatWindow.event(waiting, LinkEvent.Event(ChatEvent.Error(1L, "boom", Some(s1))))._1
    assert(!other.loginNeeded)
    assert(ChatWindow.event(live.copy(connecting = Some("anthropic")),
      LinkEvent.Event(ChatEvent.Error(ChatWindow.ConnectId, "m", Some(s1), Some("login-needed"))))._1.loginNeeded)
  }

  // A model-side failure in words, an error row, never an answer.
  private def failed(code: String, message: String = "harness says so"): ChatWindowState =
    ChatWindow.event(live.copy(pending = Some(1L), nextId = 2L),
      LinkEvent.Event(ChatEvent.Error(1L, message, Some(s1), Some(code))))._1

  private def errorDraws(s: ChatWindowState): Vector[Draw.Text] =
    ChatWindow.draws(s, CellFont.Spleen16x32, 200, 25).collect { case t: Draw.Text if t.x > 0 => t }

  Vector(
    ModelFailure.NoClaude          -> "The model program `claude` is not on the agent's PATH (modules.swc.agent.path).",
    ModelFailure.LoginNeeded       -> "`claude` is not logged in. Run `claude` in a terminal and log in, then ask again.",
    ModelFailure.NoCredential      -> "No API key for this provider. Run `agentica-cred add <provider>`.",
    ModelFailure.ModeldUnavailable -> "The model service is not running: `systemctl --user status agentica-modeld`."
  ).foreach { (code, want) =>
    test(s"error $code is one error row naming the cause and the next step, never an agent row") {
      assertEquals(ModelFailure.line(code, "anything"), want)
      val s = failed(code)
      assertEquals(s.pending, None)
      assertEquals(s.transcript.chatLines.last, ChatLine(ChatRole.Error, want))
      assert(!s.transcript.lines.exists(_.role == ChatRole.Agent))
      val ds = errorDraws(s)
      assertEquals(ds.filter(_.style.fg == ChatLayout.colour(ChatRole.Error)).map(_.s).mkString, want)
      assert(!ds.exists(_.style.fg == ChatLayout.colour(ChatRole.Agent)), ds)
    }
  }

  test("an unknown code shows the code and the message, sanitised, on one line, capped") {
    val s = failed("quota\u001b[31m", "over\nthe \u0007limit\u009b" + "x" * 1000)
    val l = s.transcript.chatLines.last
    assertEquals(l.role, ChatRole.Error)
    assert(l.text.startsWith("quota[31m: over the limit"), l.text)
    assert(!l.text.contains('\n') && !l.text.exists(c => core.text.Sanitize.isControl(c.toInt)), l.text)
    assertEquals(l.text.length, ModelFailure.MaxChars)
    assertEquals(ModelFailure.line("rate-limit", "slow down"), "rate-limit: slow down")
    assertEquals(ModelFailure.line("x", "\n\n"), "x:")
  }

  test("a code-less error keeps the harness's message; after a coded error the input sends again") {
    val plain = ChatWindow.event(live.copy(pending = Some(1L), nextId = 2L), LinkEvent.Event(ChatEvent.Error(1L, "boom", Some(s1))))._1
    assertEquals(plain.transcript.chatLines.last, ChatLine(ChatRole.Error, "boom"))
    val (again, out) = ChatWindow.handle(failed(ModelFailure.NoClaude).copy(input = TextArea.of("retry")), submit)
    assertEquals(out, Vector(AgentRequest.Query(2L, "retry", Some(s1))))
    assertEquals(again.pending, Some(2L))
  }

  test("a submit returns the pane to the transcript and names the conversation by its first line, sanitised, 40 cells") {
    val on = live.copy(pane = ChatPane.ConnectorStats("fake"), input = TextArea.of("\n" + "t" * 50 + "\nmore"))
    val (s, _) = ChatWindow.handle(on, submit)
    assertEquals(s.pane, ChatPane.Transcript)
    assertEquals(s.title, Some("t" * 40))
    assertEquals(SidebarTree.rows(s.tree, 80).filter(_.active).map(_.text), Vector("  " + "t" * 40))
  }

  test("Disconnected forgets the connectors and the stats pane; a reconnect's attach keeps the conversation") {
    val s = ChatWindow.event(live.copy(pane = ChatPane.ConnectorStats("fake"), title = Some("x")), LinkEvent.Disconnected)._1
    assertEquals((s.connectors, s.pane, s.title), (Vector.empty, ChatPane.Transcript, Some("x")))
    assertEquals(ChatWindow.connected(s)._2(1), AgentRequest.Attach(JoinId, s1))
  }

  private val chatted = {
    val s = ChatWindow.handle(live.copy(input = TextArea.of("first")), submit)._1
    ChatWindow.event(ChatWindow.event(s, text(0L, "answer"))._1, LinkEvent.Event(ChatEvent.Done(0L, 0L, 0L, Some(s1))))._1
  }

  test("a session gone means a new conversation: the old one on the list, its transcript kept; a click brings it back, attached") {
    val gone = ChatWindow.event(chatted.copy(pending = Some(9L)), LinkEvent.Event(ChatEvent.Error(9L, "no session: s-1", Some(s1))))._1
    val up = ChatWindow.event(gone, opened("s-2"))._1
    assertEquals(up.transcript.chatLines, Vector(ChatLine(ChatRole.Error, "no session: s-1")))
    val rows = SidebarTree.rows(up.tree, 40).map(r => (r.text, r.active))
    assert(rows.contains(("  first", false)), rows)
    assert(rows.contains(("  (new)", true)), rows)
    val onOld = (1 to 5).foldLeft(onSidebar(up))((s, _) => press(s, WidgetInput.Down))
    assertEquals(SidebarTree.node(onOld.tree) match { case SidebarTree.Node.Conversation(_, t, _, _, _) => t; case _ => "" }, "first")
    val (back, out) = ChatWindow.handle(onOld, WindowInput.Key(WidgetInput.Submit))
    assertEquals(out, Vector(AgentRequest.Attach(JoinId, s1)))
    assertEquals(back.transcript.chatLines, Vector(ChatLine(ChatRole.User, "first"), agentLine("answer")))
    assertEquals((back.session, back.joining, back.title), (Some(s1), true, Some("first")))
    assertEquals(ChatWindow.handle(ChatWindow.event(back, attachedDone(s1))._1.copy(input = TextArea.of("q"), focus = WindowFocus.Editor), submit)._2.map {
      case q: AgentRequest.Query => q.session; case _ => None }, Vector(Some(s1)))
    val (still, none) = ChatWindow.handle(onOld.copy(pending = Some(4L)), WindowInput.Key(WidgetInput.Submit))
    assertEquals((still.status, none), (Some(ChatWindow.ConversationBusy), Vector.empty))
  }

  test("a query held through a refused attach keeps its line in the new conversation") {
    val up = ChatWindow.connected(chatted.copy(input = TextArea.of("again")))._1
    val held = ChatWindow.handle(up, submit)._1
    val (s, out) = ChatWindow.event(held, LinkEvent.Event(ChatEvent.Error(JoinId, "no session: s-1", Some(s1))))
    assertEquals(out, Vector(AgentRequest.Open(JoinId)))
    assertEquals(s.transcript.chatLines, Vector(ChatLine(ChatRole.User, "again"), ChatLine(ChatRole.Error, "session: no session: s-1")))
    assertEquals(ChatWindow.event(s, opened("s-2"))._2.collect { case q: AgentRequest.Query => q.session }, Vector(Some(SessionId("s-2"))))
  }

  private val snapshot = GraphSnapshot(
    List(GraphNode(1L, "User", lines = List("old q")), GraphNode(2L, "Assistant", lines = List("a1", "a2")),
      GraphNode(3L, "User", pruned = true, lines = List("pruned")), GraphNode(4L, "ToolCall", lines = List("t")), GraphNode(5L, "Note", lines = List("n"))),
    List(GraphConversation("c-1", "stored one"), GraphConversation("c-2", "<conv>")), Some(SessionId("s-3")))

  test("group B: graph lists stored conversations; one with no title to tell it by stays off the list") {
    val s = ChatWindow.event(live, LinkEvent.Graph(snapshot))._1
    assertEquals(s.transcript.chatLines, Vector.empty)
    val texts = SidebarTree.rows(s.tree, 40).map(_.text)
    assert(texts.contains("  stored one"), texts)
    assert(!texts.exists(_.contains("<conv>")), texts)
  }

  private def onStored(s: ChatWindowState) =
    val rows = SidebarTree.rows(s.tree, 40).indexWhere(_.text == "  stored one")
    (1 to rows).foldLeft(onSidebar(s))((a, _) => press(a, WidgetInput.Down))

  test("group B: a stored conversation opens by its conv and fills the transcript from its graph, pruned and notes left out") {
    val listedStored = ChatWindow.event(chatted, LinkEvent.Graph(snapshot.copy(session = Some(s1))))._1
    val (s, out) = ChatWindow.handle(onStored(listedStored), WindowInput.Key(WidgetInput.Submit))
    assertEquals(out, Vector(AgentRequest.Open(JoinId, conv = Some("c-1"))))
    assertEquals((s.transcript.lines.length, s.joining, s.conv), (0, true, Some("c-1")))
    val up = ChatWindow.event(s, opened("s-3"))._1
    assertEquals(up.session, Some(SessionId("s-3")))
    val shown = ChatWindow.event(up, LinkEvent.Graph(snapshot))._1
    assertEquals(shown.transcript.chatLines, Vector(ChatLine(ChatRole.User, "old q"), agentLine("a1\na2"), ChatLine(ChatRole.Tool, "t")))
    assertEquals(shown.loadGraph, false)
    val texts = SidebarTree.rows(shown.tree, 40).map(r => (r.text, r.active))
    assertEquals(texts.count(_._1 == "  stored one"), 1)
    assert(texts.contains(("  stored one", true)), texts)
    assert(texts.contains(("  first", false)), texts)
    assertEquals(ChatWindow.event(shown, LinkEvent.Graph(snapshot.copy(nodes = Nil)))._1.transcript.chatLines, shown.transcript.chatLines)
  }

  test("group B: a graph of another session fills nothing; a stored one a live session owns is that session's entry") {
    val listedStored = ChatWindow.event(chatted, LinkEvent.Graph(snapshot.copy(session = Some(s1))))._1
    val clicked = ChatWindow.handle(onStored(listedStored), WindowInput.Key(WidgetInput.Submit))._1
    val other = ChatWindow.event(ChatWindow.event(clicked, opened("s-3"))._1, LinkEvent.Graph(snapshot.copy(session = Some(SessionId("s-9")))))._1
    assertEquals(other.transcript.lines.length, 0)
    val owned = ChatWindow.event(clicked, opened("s-1"))._1
    assertEquals(owned.transcript.chatLines, Vector(ChatLine(ChatRole.User, "first"), agentLine("answer")))
    assertEquals((owned.loadGraph, owned.conv, owned.archived.length), (false, Some("c-1"), 0))
  }

  test("group B: a refused open of a stored conversation is one error line and the default session") {
    val listedStored = ChatWindow.event(chatted, LinkEvent.Graph(snapshot.copy(session = Some(s1))))._1
    val clicked = ChatWindow.handle(onStored(listedStored), WindowInput.Key(WidgetInput.Submit))._1
    val (s, out) = ChatWindow.event(clicked, LinkEvent.Event(ChatEvent.Error(JoinId, "open: no conversation: c-1")))
    assertEquals(out, Vector.empty)
    assertEquals(s.transcript.chatLines, Vector(ChatLine(ChatRole.Error, "session: open: no conversation: c-1")))
    assertEquals((s.conv, s.loadGraph, s.joining), (None, false, false))
  }

  // ── The Conversations node knows its own conversation ──

  private def convGraph(session: SessionId, conv: String, stored: List[GraphConversation] = Nil) =
    LinkEvent.Graph(GraphSnapshot(Nil, stored, Some(session), conv = Some(conv)))

  test("an own graph's conv is the conversation's; a foreign graph's is not") {
    assertEquals(chatted.conv, None)
    assertEquals(ChatWindow.event(chatted, convGraph(SessionId("s-9"), "c-9"))._1.conv, None)
    val (s, out) = ChatWindow.event(chatted, convGraph(s1, "c-1"))
    assertEquals((s.conv, s.status, out), (Some("c-1"), None, Vector.empty))
    assertEquals(ChatWindow.event(s, convGraph(SessionId("s-9"), "c-9"))._1.conv, Some("c-1"))
    assertEquals(ChatWindow.event(s, LinkEvent.Graph(GraphSnapshot(Nil, Nil, Some(s1))))._1.conv, Some("c-1"))
  }

  test("a second own graph naming another conv keeps the first and says so on the status line") {
    val first = ChatWindow.event(chatted, convGraph(s1, "c-1"))._1
    val same = ChatWindow.event(first, convGraph(s1, "c-1"))._1
    assertEquals((same.conv, same.status, same.log.length), (Some("c-1"), None, first.log.length))
    val other = ChatWindow.event(first, convGraph(s1, "c-2"))._1
    assertEquals((other.conv, other.status), (Some("c-1"), Some(ChatWindow.ConvChangedLine)))
    assertEquals(other.log.lastOption.map(_.text), Some("graph: conv changed"))
  }

  test("a conversation left for a second session is listed once, under its session, when the harness lists its conv") {
    val listedFirst = ChatWindow.event(chatted, LinkEvent.Event(ChatEvent.Sessions(ChatWindow.SessionsId,
      List(SessionItem("s-1", "fake", "one", "idle")))))._1
    val named = ChatWindow.event(listedFirst, convGraph(s1, "c-1"))._1
    val connector = named.copy(focus = WindowFocus.Sidebar, tree = SidebarTree.drawn(named.tree).find(l => SidebarTree.node(l) match
      case SidebarTree.Node.Connector(i, _) => i.id == "fake"
      case _ => false).get)
    val (asked, out) = ChatWindow.handle(connector, WindowInput.Key(WidgetInput.Character('n')))
    assertEquals(out, Vector(AgentRequest.Open(ChatWindow.OpenId, connector = Some("fake"))))
    val second = ChatWindow.event(asked, LinkEvent.Opened(ChatWindow.OpenId, SessionId("s-2")))._1
    assertEquals((second.session, second.conv, second.archived.map(_.conv)), (Some(SessionId("s-2")), None, Vector(Some("c-1"))))
    val both = ChatWindow.event(second, LinkEvent.Event(ChatEvent.Sessions(ChatWindow.SessionsId,
      List(SessionItem("s-1", "fake", "one", "idle"), SessionItem("s-2", "fake", "two", "idle")))))._1
    val stored = List(GraphConversation("c-1", "first"), GraphConversation("c-7", "elsewhere"))
    val s = ChatWindow.event(both, convGraph(SessionId("s-2"), "c-2", stored))._1
    assertEquals(s.conv, Some("c-2"))
    val rows = SidebarTree.rows(s.tree, 40).map(_.text)
    assertEquals(rows.count(_.trim == "first"), 1, rows)
    assertEquals(rows.slice(rows.indexWhere(_.endsWith(" one")), rows.indexWhere(_.endsWith(" one")) + 2).map(_.trim).last, "first", rows)
    assert(rows.contains("  elsewhere"), rows)
    // An older harness names no conv: the stored row comes back as before.
    val older = ChatWindow.event(ChatWindow.event(ChatWindow.event(asked.copy(conv = None), LinkEvent.Opened(ChatWindow.OpenId, SessionId("s-2")))._1,
      LinkEvent.Event(ChatEvent.Sessions(ChatWindow.SessionsId,
        List(SessionItem("s-1", "fake", "one", "idle"), SessionItem("s-2", "fake", "two", "idle")))))._1,
      LinkEvent.Graph(GraphSnapshot(Nil, stored, Some(SessionId("s-2")))))._1
    assertEquals(SidebarTree.rows(older.tree, 40).map(_.text).count(_.trim == "first"), 2)
  }

  // ── Bookmark roots are graph node ids ──

  /** Query 1 failed after a partial reply (the harness logs its User alone), query 2 answered. */
  private val twoQueries = ChatWindowState(agent = AgentStatus.Connected, session = Some(s1), nextId = 9L,
    features = Set("graph", "bookmark", "promote"),
    transcript = Transcript.empty.append(1L, ChatRole.User, "q1").append(1L, ChatRole.Agent, "a1")
      .append(1L, ChatRole.Error, "boom").append(2L, ChatRole.User, "q2").append(2L, ChatRole.Agent, "a2"))
  private val twoGraph = GraphSnapshot(
    List(GraphNode(7L, "User", lines = List("q1")), GraphNode(8L, "User", lines = List("q2")), GraphNode(9L, "Assistant", lines = List("a2"))),
    Nil, Some(s1))

  test("the second agent line bookmarks its graph node, never its LineId") {
    val s = ChatWindow.event(twoQueries, LinkEvent.Graph(twoGraph))._1
    val second = id(s, 4)
    val (b, out) = ChatWindow.dispatch(s, UiIntent.Bookmark(Set(second)))
    assertEquals(out, Vector(AgentRequest.Bookmark("bookmark-1", List(9L), Some(s1))))
    assertEquals(b.status, Some("bookmark: bookmark-1"))
    assert(!out.toString.contains(second.value.toString), out)
    assertEquals(ChatWindow.dispatch(s, UiIntent.Bookmark(Set(id(s, 0), id(s, 3), second)))._2,
      Vector(AgentRequest.Bookmark("bookmark-1", List(7L, 8L, 9L), Some(s1))))
  }

  test("a selection with a line that has no node sends nothing: the status line says so") {
    val s = ChatWindow.event(twoQueries, LinkEvent.Graph(twoGraph))._1
    for line <- List(1, 2) do // the failed query's partial reply, the window's error line
      val (r, out) = ChatWindow.dispatch(s, UiIntent.Bookmark(Set(id(s, line), id(s, 4))))
      assertEquals(out, Vector.empty)
      assertEquals((r.status, r.bookmarks), (Some(ChatWindow.NotInGraph), 0L))
    val (none, out) = ChatWindow.dispatch(twoQueries, UiIntent.Bookmark(Set(id(twoQueries, 4))))
    assertEquals((out, none.status), (Vector.empty, Some(ChatWindow.NotInGraph)))
  }

  test("a graph of a foreign session never feeds the map; a new conversation forgets it") {
    val foreign = ChatWindow.event(twoQueries, LinkEvent.Graph(twoGraph.copy(session = Some(SessionId("s-9")))))._1
    assertEquals(foreign.nodeIds, Map.empty[LineId, Long])
    assertEquals(ChatWindow.dispatch(foreign, UiIntent.Bookmark(Set(id(foreign, 4))))._2, Vector.empty)
    val none = ChatWindow.event(twoQueries.copy(session = None), LinkEvent.Graph(twoGraph.copy(session = None)))._1
    assertEquals(none.nodeIds, Map.empty[LineId, Long])
    val mine = ChatWindow.event(twoQueries, LinkEvent.Graph(twoGraph))._1
    assertEquals(mine.nodeIds.size, 3)
    val gone = ChatWindow.event(mine.copy(pending = Some(5L)), LinkEvent.Event(ChatEvent.Error(5L, "no session: s-1", Some(s1))))._1
    assertEquals(gone.nodeIds, Map.empty[LineId, Long])
  }

  test("Promote follows the same rule: node ids on the wire, nothing for an unmapped line") {
    val s = ChatWindow.event(twoQueries, LinkEvent.Graph(twoGraph))._1
    assertEquals(ChatWindow.dispatch(s, UiIntent.Promote(Set(id(s, 4)), PromoteAs.Fragment))._2,
      Vector(AgentRequest.Bookmark("bookmark-1", List(9L), Some(s1)), AgentRequest.Promote(9L, "bookmark-1", "fragment", Some(s1))))
    val (r, out) = ChatWindow.dispatch(s, UiIntent.Promote(Set(id(s, 2)), PromoteAs.Skill))
    assertEquals(out, Vector.empty)
    assertEquals((r.status, r.promoting, r.nextId), (Some(ChatWindow.NotInGraph), None, 9L))
  }

  test("a stored conversation's loaded lines map to the nodes they came from") {
    val listedStored = ChatWindow.event(chatted, LinkEvent.Graph(snapshot.copy(session = Some(s1))))._1
    val clicked = ChatWindow.handle(onStored(listedStored), WindowInput.Key(WidgetInput.Submit))._1
    val shown = ChatWindow.event(ChatWindow.event(clicked, opened("s-3"))._1, LinkEvent.Graph(snapshot))._1
    assertEquals(shown.transcript.lines.map(l => shown.nodeIds.get(l.id)), Vector(Some(1L), Some(2L), None))
  }

  // ── Graph deltas ──

  private val deltaWindow = twoQueries.copy(features = Set("bookmark", "graph-delta"))
  /** The harness's lines for `twoQueries` as an opted-in connection gets them: q1's turn whole, q2's turn as a delta. */
  private val fullOne = GraphSnapshot(List(GraphNode(7L, "User", lines = List("q1"))), Nil, Some(s1), seq = Some(4L))
  private val deltaTwo = GraphSnapshot(List(GraphNode(8L, "User", lines = List("q2")), GraphNode(9L, "Assistant", lines = List("a2"))),
    Nil, Some(s1), delta = true, base = Some(4L), seq = Some(5L))
  private val resyncAttach = Vector(AgentRequest.Attach(ChatWindow.ResyncId, s1))

  test("connected asks for graph-delta; the feature is kept only when the harness's hello lists it") {
    val (up, out) = ChatWindow.connected(ChatWindowState())
    assertEquals(out.head, AgentRequest.Hello(2, List("graph-delta")))
    assert(ChatWindow.event(up, LinkEvent.Hello(2, List("bookmark", "graph-delta")))._1.features("graph-delta"))
    assert(!ChatWindow.event(up, LinkEvent.Hello(2, List("bookmark")))._1.features("graph-delta"))
    assert(!ChatWindow.event(up, LinkEvent.Hello(1, List("graph-delta")))._1.features("graph-delta"))
  }

  test("with graph-delta a delta merges into the kept map: b resolves the second query's node through it") {
    val full = ChatWindow.event(deltaWindow, LinkEvent.Graph(fullOne))._1
    assertEquals((full.graph.seq, full.graph.nodes.keySet, full.nodeIds.values.toSet), (Some(4L), Set(7L), Set(7L)))
    val (s, out) = ChatWindow.event(full, LinkEvent.Graph(deltaTwo))
    assertEquals(out, Vector.empty)
    assertEquals((s.graph.seq, s.graph.nodes.keySet, s.status), (Some(5L), Set(7L, 8L, 9L), None))
    assertEquals(ChatWindow.dispatch(s, UiIntent.Bookmark(Set(id(s, 4))))._2, Vector(AgentRequest.Bookmark("bookmark-1", List(9L), Some(s1))))
    assertEquals(ChatWindow.dispatch(s, UiIntent.Bookmark(Set(id(s, 0), id(s, 3))))._2,
      Vector(AgentRequest.Bookmark("bookmark-1", List(7L, 8L), Some(s1))))
    // A delta with no node (a `pin`, a bookmark) keeps the map and brings the bookmarks; a prune takes the line's node away.
    val marked = ChatWindow.event(s, LinkEvent.Graph(GraphSnapshot(Nil, Nil, Some(s1), List(GraphBookmark("m", List(9L))),
      delta = true, base = Some(5L), seq = Some(6L))))._1
    assertEquals((marked.nodeIds, marked.marks, marked.graph.seq), (s.nodeIds, Vector(GraphBookmark("m", List(9L))), Some(6L)))
    val pruned = ChatWindow.event(marked, LinkEvent.Graph(GraphSnapshot(List(GraphNode(9L, "Assistant", pruned = true, lines = List("a2"))),
      Nil, Some(s1), delta = true, base = Some(6L), seq = Some(7L))))._1
    assertEquals(pruned.nodeIds.values.toSet, Set(7L, 8L))
  }

  test("without graph-delta in hello's answer a delta is out of order: one Attach, never merged") {
    val full = ChatWindow.event(twoQueries, LinkEvent.Graph(fullOne))._1
    val (s, out) = ChatWindow.event(full, LinkEvent.Graph(deltaTwo))
    assertEquals(out, resyncAttach)
    assertEquals((s.graph, s.nodeIds, s.status, s.resync), (full.graph, full.nodeIds, Some(GraphState.OutOfOrder), true))
    assertEquals(s.transcript, full.transcript)
  }

  test("a gap is the status line and one Attach; a second gap before the whole snapshot sends none; the snapshot resyncs") {
    val full = ChatWindow.event(deltaWindow, LinkEvent.Graph(fullOne))._1
    val gap = deltaTwo.copy(base = Some(5L), seq = Some(6L))
    val (one, first) = ChatWindow.event(full, LinkEvent.Graph(gap))
    assertEquals((first, one.status, one.resync, one.graph), (resyncAttach, Some(GraphState.OutOfOrder), true, full.graph))
    val (two, second) = ChatWindow.event(one.copy(status = None), LinkEvent.Graph(gap.copy(base = Some(6L), seq = Some(7L))))
    assertEquals((second, two.status, two.graph), (Vector.empty, Some(GraphState.OutOfOrder), full.graph))
    // Even a delta that would follow the kept map is dropped while the whole snapshot is on its way.
    val (three, third) = ChatWindow.event(two, LinkEvent.Graph(deltaTwo))
    assertEquals((third, three.graph, three.nodeIds, three.resync), (Vector.empty, full.graph, full.nodeIds, true))
    // The attach's own `done` is part of no query.
    assertEquals(ChatWindow.event(two, LinkEvent.Event(ChatEvent.Done(ChatWindow.ResyncId, 0L, 0L, Some(s1)))), (two, Vector.empty))
    val whole = GraphSnapshot(fullOne.nodes ++ deltaTwo.nodes, Nil, Some(s1), seq = Some(7L))
    val (back, none) = ChatWindow.event(two, LinkEvent.Graph(whole))
    assertEquals((none, back.resync, back.graph.seq, back.nodeIds.values.toSet), (Vector.empty, false, Some(7L), Set(7L, 8L, 9L)))
    // Resynced: the next gap asks again.
    assertEquals(ChatWindow.event(back, LinkEvent.Graph(gap.copy(base = Some(9L))))._2, resyncAttach)
    // A refused resync is the status line, and the next gap asks again; a join on its way already brings the snapshot.
    val refused = ChatWindow.event(one, LinkEvent.Event(ChatEvent.Error(ChatWindow.ResyncId, "no", Some(s1))))._1
    assertEquals((refused.resync, refused.status), (false, Some("no")))
    assertEquals(ChatWindow.event(full.copy(joining = true), LinkEvent.Graph(gap))._2, Vector.empty)
    assertEquals(ChatWindow.event(one, LinkEvent.Disconnected)._1.resync, false)
  }

  test("a delta of a foreign session neither merges nor resyncs; its conversations still list") {
    val full = ChatWindow.event(deltaWindow, LinkEvent.Graph(fullOne))._1
    val (s, out) = ChatWindow.event(full, LinkEvent.Graph(deltaTwo.copy(session = Some(SessionId("s-9")), base = Some(40L),
      conversations = List(GraphConversation("c-9", "nine")))))
    assertEquals((out, s.graph, s.resync, s.status), (Vector.empty, full.graph, false, None))
    assertEquals(s.stored, Vector(GraphConversation("c-9", "nine")))
  }

  test("a stored conversation's transcript loads from a whole snapshot only: a delta first is a resync") {
    val listedStored = ChatWindow.event(chatted.copy(features = Set("graph-delta")), LinkEvent.Graph(snapshot.copy(session = Some(s1))))._1
    val clicked = ChatWindow.handle(onStored(listedStored), WindowInput.Key(WidgetInput.Submit))._1
    val joined = ChatWindow.event(clicked, opened("s-3"))._1
    val s3 = SessionId("s-3")
    val (waiting, out) = ChatWindow.event(joined, LinkEvent.Graph(GraphSnapshot(Nil, Nil, Some(s3), delta = true, base = Some(1L), seq = Some(2L))))
    assertEquals((out, waiting.loadGraph, waiting.transcript.lines), (Vector(AgentRequest.Attach(ChatWindow.ResyncId, s3)), true, Vector.empty))
    val shown = ChatWindow.event(waiting, LinkEvent.Graph(snapshot.copy(seq = Some(2L))))._1
    assertEquals((shown.loadGraph, shown.resync, shown.graph.seq), (false, false, Some(2L)))
    assertEquals(shown.transcript.lines.map(l => shown.nodeIds.get(l.id)), Vector(Some(1L), Some(2L), None))
  }

  test("lock (wipe), a new conversation and a restored one reset the node map") {
    val s = ChatWindow.event(ChatWindow.event(deltaWindow, LinkEvent.Graph(fullOne))._1, LinkEvent.Graph(deltaTwo))._1
    val gapped = ChatWindow.event(s, LinkEvent.Graph(deltaTwo.copy(base = Some(9L))))._1
    assertEquals((gapped.resync, gapped.graph.nodes.size), (true, 3))
    val locked = ChatWindow.lock(gapped, wipe = true)._1
    assertEquals((locked.graph, locked.resync, locked.nodeIds), (GraphState.empty, false, Map.empty[LineId, Long]))
    assertEquals(ChatWindow.lock(gapped, wipe = false)._1.graph, gapped.graph)
    // After the wipe the map stands at no snapshot: the next delta is its base, no Attach.
    val after = ChatWindow.event(locked, LinkEvent.Graph(deltaTwo.copy(base = Some(5L), seq = Some(6L))))
    assertEquals((after._2, after._1.graph.seq, after._1.graph.nodes.keySet, after._1.resync), (Vector.empty, Some(6L), Set(8L, 9L), false))
    val gone = ChatWindow.event(gapped.copy(pending = Some(5L)), LinkEvent.Event(ChatEvent.Error(5L, "no session: s-1", Some(s1))))._1
    assertEquals((gone.graph, gone.resync), (GraphState.empty, false))
    val other = ChatWindow.handle(secondSession(sessionsReply(gapped)), WindowInput.Key(WidgetInput.Submit))._1
    assertEquals((other.graph, other.resync), (GraphState.empty, false))
  }

  // ── The wiped map keeps following deltas ──

  test("a wipe on lock keeps following deltas") {
    val one = GraphSnapshot(List(GraphNode(1L, "User", lines = List("q1")), GraphNode(2L, "Assistant", lines = List("secret 1"))),
      Nil, Some(s1), seq = Some(1L))
    val two = GraphSnapshot(List(GraphNode(3L, "User", lines = List("q2")), GraphNode(4L, "Assistant", lines = List("secret 2"))),
      Nil, Some(s1), delta = true, base = Some(1L), seq = Some(2L))
    val followed = ChatWindow.event(ChatWindow.event(deltaWindow, LinkEvent.Graph(one))._1, LinkEvent.Graph(two))._1
    assertEquals((followed.graph.seq, followed.graph.nodes.size), (Some(2L), 4))
    val locked = ChatWindow.lock(followed, wipe = true)._1
    val (sent, query) = ChatWindow.handle(ChatWindow.handle(locked, WindowInput.Paste("q3"))._1, submit)
    val qid = sent.pending.get
    assertEquals(query, Vector(AgentRequest.Query(qid, "q3", Some(s1))))
    val answered = ChatWindow.event(ChatWindow.event(sent, text(qid, "a3"))._1, LinkEvent.Event(ChatEvent.Done(qid, 0L, 0L, Some(s1))))._1
    val three = GraphSnapshot(List(GraphNode(5L, "User", lines = List("q3")), GraphNode(6L, "Assistant", lines = List("a3"))),
      Nil, Some(s1), delta = true, base = Some(2L), seq = Some(3L))
    val (s, out) = ChatWindow.event(answered, LinkEvent.Graph(three))
    assertEquals(out, Vector.empty)
    assertNotEquals(s.status, Some(GraphState.OutOfOrder))
    assertEquals((s.resync, s.graph.seq, s.graph.nodes.keySet), (false, Some(3L), Set(5L, 6L)))
    assert(!s.graph.ordered.exists(_.lines.exists(_.startsWith("secret"))), s.graph.toString)
    val reply = s.transcript.lines.indexWhere(l => l.role == ChatRole.Agent && l.text == "a3")
    assertEquals(ChatWindow.dispatch(s, UiIntent.Bookmark(Set(id(s, reply))))._2.collect { case AgentRequest.Bookmark(_, roots, sess) => (roots, sess) },
      Vector((List(6L), Some(s1))))
  }

  test("a resync snapshot over the cap does not freeze the map") {
    val full = ChatWindow.event(deltaWindow, LinkEvent.Graph(fullOne))._1
    val gap = deltaTwo.copy(base = Some(5L), seq = Some(6L))
    val (asked, attach) = ChatWindow.event(full, LinkEvent.Graph(gap))
    assertEquals((attach, asked.resync), (resyncAttach, true))
    val (dropped, none) = ChatWindow.event(asked, LinkEvent.Malformed(LineReader.TooLongGraph))
    assertEquals((none, dropped.resync, dropped.status, dropped.graph), (Vector.empty, false, Some(ChatWindow.GraphTooLargeLine), GraphState.empty))
    val next = GraphSnapshot(List(GraphNode(10L, "User", lines = List("q3"))), Nil, Some(s1), delta = true, base = Some(7L), seq = Some(8L))
    val (merged, quiet) = ChatWindow.event(dropped, LinkEvent.Graph(next))
    assertEquals((quiet, merged.resync, merged.graph.seq, merged.graph.nodes.keySet), (Vector.empty, false, Some(8L), Set(10L)))
    val (later, again) = ChatWindow.event(merged, LinkEvent.Graph(next.copy(base = Some(10L), seq = Some(11L))))
    assertEquals((again, later.resync), (resyncAttach, true))
    // Without a resync pending the too-long line keeps the map as before.
    assertEquals(ChatWindow.event(merged, LinkEvent.Malformed(LineReader.TooLongGraph))._1.graph, merged.graph)
  }

  // ── The Bookmarks root ──

  private val marksGraph = twoGraph.copy(bookmarks = List(GraphBookmark("bookmark-1", List(9L)), GraphBookmark("bookmark-2", List(7L, 8L))))
  private def bookmarkRow(s: ChatWindowState, name: String) = cursorOn(s, {
    case SidebarTree.Node.Bookmark(n, _) => n == name
    case _ => false
  })
  private val uKey = WindowInput.Key(WidgetInput.Character('u'))

  test("an own-session graph fills the Bookmarks rows; a foreign one leaves them; lock and a new conversation clear them") {
    val s = ChatWindow.event(twoQueries, LinkEvent.Graph(marksGraph))._1
    assertEquals(s.marks, Vector(GraphBookmark("bookmark-1", List(9L)), GraphBookmark("bookmark-2", List(7L, 8L))))
    val rows = rowsOf(s)
    assertEquals(rows.slice(rows.indexOf("▾ Bookmarks"), rows.indexOf("▾ Agents")), Vector("▾ Bookmarks", "  bookmark-1 (1)", "  bookmark-2 (2)"))
    assert(rows.indexOf("▾ Conversations") < rows.indexOf("▾ Bookmarks"), rows)
    val foreign = ChatWindow.event(s, LinkEvent.Graph(twoGraph.copy(session = Some(SessionId("s-9")))))._1
    assertEquals(foreign.marks, s.marks)
    assertEquals(ChatWindow.event(twoQueries, LinkEvent.Graph(marksGraph.copy(session = Some(SessionId("s-9")))))._1.marks, Vector.empty)
    val locked = ChatWindow.lock(s, wipe = true)._1
    assertEquals(locked.marks, Vector.empty)
    assert(!rowsOf(locked).exists(_.contains("bookmark-")), rowsOf(locked))
    assertEquals(ChatWindow.lock(s, wipe = false)._1.marks, s.marks)
    val gone = ChatWindow.event(s.copy(pending = Some(5L)), LinkEvent.Event(ChatEvent.Error(5L, "no session: s-1", Some(s1))))._1
    assertEquals(gone.marks, Vector.empty)
    val unmarked = ChatWindow.event(s, LinkEvent.Graph(twoGraph))._1
    assertEquals(unmarked.marks, Vector.empty)
  }

  test("Return on a bookmark row selects exactly the lines mapped to its roots and focuses the transcript") {
    val s = ChatWindow.event(twoQueries, LinkEvent.Graph(marksGraph))._1
    val (one, out) = ChatWindow.handle(bookmarkRow(s, "bookmark-1"), returnKey)
    assertEquals(out, Vector.empty)
    assertEquals((one.selected, one.cursor, one.focus), (Set(id(s, 4)), Some(id(s, 4)), WindowFocus.Transcript))
    val (two, _) = ChatWindow.handle(bookmarkRow(s, "bookmark-2"), returnKey)
    assertEquals(two.selected, Set(id(s, 0), id(s, 3)))
    assertEquals((two.cursor, two.anchor), (Some(id(s, 0)), Some(id(s, 0))))
    assertEquals(ChatWindow.transcriptRows(two, Rect(0, 0, 40, 2)).map(_.text).headOption, Some("q1"))
    val stale = s.copy(marks = Vector(GraphBookmark("bookmark-9", List(99L))))
    val (none, nothing) = ChatWindow.handle(bookmarkRow(ChatWindow.event(stale, LinkEvent.Hello(2, List("bookmark")))._1, "bookmark-9"), returnKey)
    assertEquals((nothing, none.status, none.selected, none.focus), (Vector.empty, Some(ChatWindow.BookmarkNoLine), Set.empty[LineId], WindowFocus.Sidebar))
  }

  test("u on a bookmark row emits one Unmark with the session; the row stays until the next graph") {
    val s = ChatWindow.event(twoQueries, LinkEvent.Graph(marksGraph))._1
    val (u, out) = ChatWindow.handle(bookmarkRow(s, "bookmark-2"), uKey)
    assertEquals(out, Vector(AgentRequest.Unmark("bookmark-2", Some(s1))))
    assertEquals(u.marks, s.marks)
    assertEquals(ChatWindow.handle(cursorOn(s, _ == SidebarTree.Node.Bookmarks()), uKey)._2, Vector.empty)
    val after = ChatWindow.event(u, LinkEvent.Graph(marksGraph.copy(bookmarks = marksGraph.bookmarks.take(1))))._1
    assert(!rowsOf(after).exists(_.contains("bookmark-2")), rowsOf(after))
    val (gated, none) = ChatWindow.handle(bookmarkRow(s, "bookmark-2").copy(features = Set.empty), uKey)
    assertEquals((none, gated.status), (Vector.empty, Some(ChatWindow.NoGraphBookmark)))
  }

  test("a harness without the bookmark feature shows no Bookmarks root") {
    val plain = ChatWindow.event(twoQueries.copy(features = Set("graph")), LinkEvent.Graph(marksGraph))._1
    assert(!rowsOf(plain).exists(_.contains("Bookmarks")), rowsOf(plain))
    val v1 = ChatWindow.event(ChatWindow.connected(ChatWindowState())._1, LinkEvent.Hello(1, List("bookmark")))._1
    assert(!rowsOf(v1).exists(_.contains("Bookmarks")), rowsOf(v1))
    val v2 = ChatWindow.event(ChatWindow.connected(ChatWindowState())._1, LinkEvent.Hello(2, List("bookmark")))._1
    assert(rowsOf(v2).contains("▾ Bookmarks"), rowsOf(v2))
    assert(!rowsOf(ChatWindow.event(v2, LinkEvent.Disconnected)._1).exists(_.contains("Bookmarks")))
  }

  // ── The Agents node ──

  private val s2 = SessionId("s-2")
  private val SessionsId = ChatWindow.SessionsId
  private val OpenId = ChatWindow.OpenId
  private val items = List(SessionItem("s-1", "fake", "first", "idle"), SessionItem("s-2", "anthropic", "second", "busy"))
  private def sessionsReply(s: ChatWindowState, is: List[SessionItem] = items) =
    ChatWindow.event(s, LinkEvent.Event(ChatEvent.Sessions(SessionsId, is)))._1
  private val agentsLive = sessionsReply(live)
  private def rowsOf(s: ChatWindowState) = SidebarTree.rows(s.tree, 40).map(_.text)
  private def cursorOn(s: ChatWindowState, p: SidebarTree.Node => Boolean) =
    val l = SidebarTree.drawn(s.tree).find(l => p(SidebarTree.node(l))).get
    s.copy(tree = l, focus = WindowFocus.Sidebar)
  private def secondSession(s: ChatWindowState) = cursorOn(s, {
    case SidebarTree.Node.Session("s-2", _, _, _, _) => true
    case _ => false
  })
  private def connectorRow(s: ChatWindowState, id: String) = cursorOn(s, {
    case SidebarTree.Node.Connector(i, _) => i.id == id
    case _ => false
  })
  private val returnKey = WindowInput.Key(WidgetInput.Submit)
  private val nKey = WindowInput.Key(WidgetInput.Character('n'))

  test("link up: one sessions line after connectors; its reply lists the sessions, the current one flagged; another id is ignored") {
    val (up, lines) = ChatWindow.connected(ChatWindowState())
    assertEquals(lines.takeRight(2), Vector(AgentRequest.Connectors(ChatWindow.ConnectorsId), AgentRequest.Sessions(SessionsId)))
    assertEquals(lines.count(_ == AgentRequest.Sessions(SessionsId)), 1)
    assertEquals(ChatWindow.event(up, opened("s-1"))._2, Vector.empty)
    assertEquals(rowsOf(agentsLive).dropRight(1).takeRight(3), Vector("▾ Agents", "  . first fake", "  * second anthropic"))
    assertEquals(SidebarTree.rows(agentsLive.tree, 40).filter(_.active).map(_.text).last, "  . first fake")
    assertEquals(ChatWindow.event(live, LinkEvent.Event(ChatEvent.Sessions(99L, items))), (live, Vector.empty))
  }

  test("a conversation sits under its session once the session is listed; one no session lists stays flat") {
    assertEquals(rowsOf(live).slice(3, 5), Vector("▾ Conversations", "  (new)"))
    assertEquals(rowsOf(agentsLive).slice(3, 6), Vector("▾ Conversations", "  first", "    (new)"))
    assertEquals(rowsOf(sessionsReply(live, List(items(1)))).slice(3, 5), Vector("▾ Conversations", "  (new)"))
  }

  test("a click on a session attaches it; its graph fills the transcript pane and only its own graph does") {
    val top = ChatWindow.sidebarLines(agentsLive).length
    val row = SidebarTree.rows(agentsLive.tree, 18).indexWhere(_.text.contains("second"))
    val stats = agentsLive.copy(pane = ChatPane.ConnectorStats("fake"))
    val (s, out) = ChatWindow.pointer(stats, WindowPointer.LeftPress(2, top + row), 80, 25)
    assertEquals(out, Vector(AgentRequest.Attach(JoinId, s2)))
    assertEquals((s.session, s.joining, s.pane, s.model), (Some(s2), true, ChatPane.Transcript, Some("anthropic")))
    val ready = ChatWindow.event(s, attachedDone(s2))._1
    assertEquals(ready.joining, false)
    def graph(id: SessionId) = LinkEvent.Graph(GraphSnapshot(List(GraphNode(0L, "Assistant", lines = List(s"line of ${id.value}"))), Nil, Some(id)))
    assertEquals(ChatWindow.event(ready, graph(s1))._1.transcript.chatLines, Vector.empty)
    assertEquals(ChatWindow.event(ready, graph(s2))._1.transcript.chatLines, Vector(ChatLine(ChatRole.Agent, "line of s-2")))
  }

  test("Return on a session row attaches; each session keeps its transcript; the shown one is only the pane") {
    val chatty = ChatWindow.event(agentsLive.copy(pending = Some(0L), nextId = 1L), text(0L, "of one"))._1
    val idle = ChatWindow.event(chatty, LinkEvent.Event(ChatEvent.Done(0L, 0L, 0L, Some(s1))))._1
    val (s, out) = ChatWindow.handle(secondSession(idle), returnKey)
    assertEquals(out, Vector(AgentRequest.Attach(JoinId, s2)))
    assertEquals(s.transcript.chatLines, Vector.empty)
    val there = ChatWindow.event(s, attachedDone(s2))._1
    val first = cursorOn(there, {
      case SidebarTree.Node.Session("s-1", _, _, _, _) => true
      case _ => false
    })
    val (back, again) = ChatWindow.handle(first, returnKey)
    assertEquals(again, Vector(AgentRequest.Attach(JoinId, s1)))
    assertEquals(back.session, Some(s1))
    assertEquals(back.loadGraph, false)
    assertEquals(back.transcript.chatLines, Vector(ChatLine(ChatRole.Agent, "of one")))
    val shown = secondSession(there).copy(pane = ChatPane.ConnectorStats("fake"))
    val (same, nothing) = ChatWindow.handle(shown, returnKey)
    assertEquals((same.pane, nothing), (ChatPane.Transcript, Vector.empty))
  }

  test("a session click is refused while a query is pending or a join unanswered, and with the link down") {
    val busy = ChatWindow.handle(secondSession(agentsLive.copy(pending = Some(1L))), returnKey)
    assertEquals((busy._1.status, busy._2, busy._1.session), (Some(ChatWindow.ConversationBusy), Vector.empty, Some(s1)))
    val join = ChatWindow.handle(secondSession(agentsLive.copy(joining = true)), returnKey)
    assertEquals((join._1.status, join._2), (Some(ChatWindow.ConversationBusy), Vector.empty))
    val down = ChatWindow.handle(secondSession(agentsLive.copy(agent = AgentStatus.NotEnabled)), returnKey)
    assertEquals((down._1.status, down._2), (Some(ChatWindow.ConversationDown), Vector.empty))
  }

  test("n on a connector row is open for it, the shown session kept; opened makes the new one current and asks for the list") {
    val (s, out) = ChatWindow.handle(connectorRow(agentsLive, "fake"), nKey)
    assertEquals(out, Vector(AgentRequest.Open(OpenId, connector = Some("fake"))))
    assertEquals((s.session, s.opening, s.joining), (Some(s1), Some("fake"), true))
    val (cur, more) = ChatWindow.event(s, LinkEvent.Opened(OpenId, SessionId("s-3")))
    assertEquals(more, Vector(AgentRequest.Sessions(SessionsId)))
    assertEquals((cur.session, cur.opening, cur.joining, cur.model, cur.pane), (Some(SessionId("s-3")), None, false, Some("fake"), ChatPane.Transcript))
    val listed2 = sessionsReply(cur, items :+ SessionItem("s-3", "fake", "third", "idle"))
    assertEquals(SidebarTree.rows(listed2.tree, 40).filter(_.active).map(_.text).last, "  . third fake")
    assertEquals(ChatWindow.handle(cursorOn(agentsLive, _ == SidebarTree.Node.Agents()), nKey)._2, Vector.empty)
  }

  test("Return on the active connector's row is the same open; on another it connects; a click on the active one still connects") {
    val active = connectAnswer(connectorRow(agentsLive, "fake").copy(connecting = Some("fake")))._1
    assertEquals(ChatWindow.handle(active, returnKey)._2, Vector(AgentRequest.Open(OpenId, connector = Some("fake"))))
    assertEquals(ChatWindow.handle(connectorRow(active, "anthropic"), returnKey)._2, Vector(AgentRequest.Connect(ChatWindow.ConnectId, "anthropic", Some(s1))))
    val top = ChatWindow.sidebarLines(active).length
    assertEquals(ChatWindow.pointer(active, WindowPointer.LeftPress(2, top + 2), 80, 25)._2, Vector(AgentRequest.Connect(ChatWindow.ConnectId, "fake", Some(s1))))
  }

  test("a refused new session keeps the shown one; login-needed is the status line; a query typed meanwhile goes to the kept session") {
    val (s, _) = ChatWindow.handle(connectorRow(agentsLive, "anthropic"), nKey)
    val login = ChatWindow.event(s, LinkEvent.Event(ChatEvent.Error(OpenId, "no", None, Some(ChatWindow.LoginNeededCode))))._1
    assertEquals((login.session, login.opening, login.joining, login.loginNeeded), (Some(s1), None, false, true))
    val typedIn = ChatWindow.handle(s.copy(input = TextArea.of("q"), focus = WindowFocus.Editor), submit)
    assertEquals(typedIn._2, Vector.empty)
    val (other, sent) = ChatWindow.event(typedIn._1, LinkEvent.Event(ChatEvent.Error(OpenId, "no credential", None)))
    assertEquals(sent, Vector(AgentRequest.Query(0L, "q", Some(s1))))
    assertEquals(other.status, Some("no credential"))
  }

  test("new session: refused with a query pending, a join unanswered or the link down; a late opened is ignored; Disconnected forgets the list") {
    assertEquals(ChatWindow.handle(connectorRow(agentsLive.copy(pending = Some(1L)), "fake"), nKey)._2, Vector.empty)
    assertEquals(ChatWindow.handle(connectorRow(agentsLive.copy(joining = true), "fake"), nKey)._2, Vector.empty)
    assertEquals(ChatWindow.handle(connectorRow(agentsLive.copy(agent = AgentStatus.NotEnabled), "fake"), nKey)._2, Vector.empty)
    assertEquals(ChatWindow.event(agentsLive, LinkEvent.Opened(OpenId, SessionId("s-9"))), (agentsLive, Vector.empty))
    val (s, _) = ChatWindow.handle(connectorRow(agentsLive, "fake"), nKey)
    val down = ChatWindow.event(s, LinkEvent.Disconnected)._1
    assertEquals((down.sessions, down.opening), (Vector.empty, None))
    assertEquals(rowsOf(down).dropRight(1).last, "▾ Agents")
  }

  test("the shown session's row is busy while a query is pending, and the connector it connects to is on its row") {
    val waiting = ChatWindow.handle(agentsLive.copy(input = TextArea.of("q")), submit)._1
    assert(rowsOf(waiting).contains("  * first fake"), rowsOf(waiting))
    val done = ChatWindow.event(waiting, LinkEvent.Event(ChatEvent.Done(0L, 0L, 0L, Some(s1))))._1
    assert(rowsOf(done).contains("  . first fake"), rowsOf(done))
    val cancelled = ChatWindow.handle(waiting.copy(focus = WindowFocus.Editor), WindowInput.Key(WidgetInput.Cancel))._1
    assert(rowsOf(cancelled).contains("  . first fake"), rowsOf(cancelled))
    val moved = connectAnswer(agentsLive.copy(connecting = Some("anthropic")))._1
    assert(rowsOf(moved).contains("  . first anthropic"), rowsOf(moved))
  }

  test("a join that is not link up's asks for the list again: a refused attach's open") {
    val up = ChatWindow.connected(ChatWindowState(session = Some(s1)))._1
    val again = ChatWindow.event(up, LinkEvent.Event(ChatEvent.Error(JoinId, "no session: s-1", Some(s1))))._1
    assertEquals(ChatWindow.event(again, opened("s-7"))._2, Vector(AgentRequest.Sessions(SessionsId)))
  }

  test("only MaxConversations stay whole") {
    val many = (1 to 40).foldLeft(chatted) { (s, i) =>
      val g = ChatWindow.event(s.copy(pending = Some(9L)), LinkEvent.Event(ChatEvent.Error(9L, "no session: x", s.session)))._1
      val up = ChatWindow.event(g, opened(s"s-$i"))._1
      up.copy(title = Some(s"t$i"), joining = false)
    }
    assertEquals(many.archived.length, ChatWindow.MaxConversations)
  }

  property("the sidebar keeps every draw on the grid, a long tree and the login line included; the cursor's row stays in view") {
    forAll(Gen.choose(0, 60), Gen.choose(0, 40), Gen.choose(0, 60)) { (cols, rows, down) =>
      val long = listed(live).copy(stored = Vector.tabulate(40)(i => GraphConversation(s"c$i", s"t$i")), loginNeeded = true)
      val s0 = ChatWindow.event(long, LinkEvent.Graph(GraphSnapshot(Nil, long.stored.toList, None)))._1.copy(focus = WindowFocus.Sidebar)
      val s = (1 to down).foldLeft(s0)((a, _) => press(a, WidgetInput.Down))
      val ds = ChatWindow.draws(s, CellFont.Spleen16x32, cols, rows)
      val cursor = SidebarTree.rows(s.tree, 18).find(_.cursor).map(_.text).get
      val shown = ds.collect { case t: Draw.Text if t.x == 0 && t.style.fg == ChatWindow.TreeText => t.s }
      val tall = rows >= ChatWindow.sidebarLines(s).length + ChatWindow.LoginNeededLine.length && cols >= 19
      ds.forall(inside(_, cols * 16, rows * 32, CellFont.Spleen16x32)) &&
        (!tall || shown.contains(SidebarTree.forFont(cursor, CellFont.Spleen16x32.has)))
    }
  }

  // ── The lock cue ──

  /** Lines, a typed editor, a query out, a selection, counts, every list: what a lock can find. */
  private val busy: ChatWindowState =
    val s0 = sessionsReply(listed(threeLines.copy(session = Some(s1))))
    val typedIn = ChatWindow.handle(s0, WindowInput.Paste("next question"))._1
    val sent = ChatWindow.handle(typedIn, WindowInput.Key(WidgetInput.Submit))._1
    val sel = press(focused(sent), WidgetInput.Up)
    sel.copy(input = TextArea.of("draft"), stored = Vector(GraphConversation("c1", "old")),
      archived = Vector(WindowConversation(9L, None, None, Some("archived"), None, threeLines.transcript)),
      log = Vector(StatusEntry(0L, "old status")))

  test("a lock with wipeOnLock true empties the window and cancels the pending query, once") {
    val pendingId = busy.pending.get
    assert(busy.transcript.lines.nonEmpty && busy.input.text.nonEmpty && busy.selected.nonEmpty)
    assert(busy.connectors.exists(_.usage != ConnectorUsage()) && busy.sessions.nonEmpty)
    val (s, out) = ChatWindow.lock(busy, wipe = true)
    assertEquals(out, Vector(AgentRequest.Cancel(pendingId, Some(s1))))
    assertEquals(s.transcript.lines, Vector.empty)
    assertEquals(s.input.text, "")
    assertEquals(s.pending, None)
    assertEquals(s.selected, Set.empty[LineId])
    assertEquals((s.cursor, s.anchor, s.menu), (None, None, None))
    assertEquals((s.stored, s.archived, s.sessions), (Vector.empty, Vector.empty, Vector.empty))
    assertEquals(s.connectors.map(_.usage).distinct, Vector(ConnectorUsage()))
    assertEquals(s.title, None)
    assertEquals(s.nodeIds, Map.empty[LineId, Long])
    assertEquals(s.log, Vector.empty)
    // The link and its session stay: the harness wipes its own registry.
    assertEquals((s.agent, s.session), (AgentStatus.Connected, Some(s1)))
    assert(!rowsOf(s).exists(r => r.contains("old") || r.contains("archived") || r.contains("first")), rowsOf(s).toString)
    assertEquals(texts(s, CellFont.Spleen8x16).map(_.s).filter(t => t.contains("next question") || t.contains("draft")), Vector.empty)
    // An answer for the cancelled query is dropped.
    assertEquals(ChatWindow.event(s, text(pendingId, "late"))._1.transcript.lines, Vector.empty)
  }

  test("a lock with wipeOnLock false changes nothing and sends nothing") {
    assertEquals(ChatWindow.lock(busy, wipe = false), (busy, Vector.empty))
  }

  test("a held query never went out, so a lock cancels nothing; an idle window sends nothing") {
    val held = busy.copy(held = Some(AgentRequest.Query(busy.pending.get, "q", None)))
    assertEquals(ChatWindow.lock(held, wipe = true)._2, Vector.empty)
    assertEquals(ChatWindow.lock(threeLines, wipe = true)._2, Vector.empty)
    assertEquals(ChatWindow.lockLine(true), "lock: wiped")
    assertEquals(ChatWindow.lockLine(false), "lock: kept (wipeOnLock false)")
  }

  test("copyText with no selection is None; two selected lines join by \\n oldest first") {
    val s0 = focused(threeLines)
    assertEquals(ChatWindow.copyText(s0), None)
    // Cursor on the newest line, then one up with Shift: the last two lines.
    val one = ChatWindow.handle(s0, WindowInput.Key(WidgetInput.Up))._1
    val sel = ChatWindow.handle(one, WindowInput.Extend(down = false))._1
    assertEquals(sel.selected, Set(id(sel, 1), id(sel, 2)))
    assertEquals(ChatWindow.copyText(sel), Some("a\nt"))
    assertEquals(ChatWindow.copyLines(sel).length, 2)
    assertEquals(ChatWindow.copiedLine(2), "copied 2 lines")
  }

  test("copyText with the editor or the sidebar focused is None") {
    val sel = focused(threeLines).copy(selected = threeLines.transcript.lines.map(_.id).toSet)
    assertEquals(ChatWindow.copyText(sel), Some("q\na\nt"))
    assertEquals(ChatWindow.copyText(sel.copy(focus = WindowFocus.Editor)), None)
    assertEquals(ChatWindow.copyText(sel.copy(focus = WindowFocus.Sidebar)), None)
  }

  test("a selection over the cap truncates at a line boundary within MaxCopyBytes") {
    // Built past the transcript's own cap, as a window holding more than it could.
    val big = "x" * (400 * 1024)
    val ls = Vector.tabulate(4)(i => TranscriptLine(LineId(1L, i), 1L, ChatRole.Agent, s"$i$big"))
    val s = ChatWindowState(transcript = Transcript(ls, 1L, 4), focus = WindowFocus.Transcript, selected = ls.map(_.id).toSet)
    val copied = ChatWindow.copyText(s).get
    assert(copied.getBytes("UTF-8").length <= ChatWindow.MaxCopyBytes, copied.length.toString)
    assertEquals(copied, ls.take(2).map(_.text).mkString("\n"))
    assertEquals(ChatWindow.copyLines(s).length, 2)
  }

  // ── The Status/log root ──

  test("noted keeps the newest 32 of 40 calls, in order; status is the newest; untrusted strips control characters") {
    val s = (0 until 40).foldLeft(ChatWindowState.empty)((a, i) => ChatWindow.noted(a, s"line $i\u0007"))
    assertEquals(s.log.length, ChatWindow.MaxLogEntries)
    assertEquals(s.log.map(_.text), (8 until 40).map(i => s"line $i").toVector)
    assertEquals(s.log.map(_.seq), (8 until 40).map(_.toLong).toVector)
    assertEquals(s.status, Some("line 39"))
  }

  test("Malformed(\"graph too long\") and a login-needed error each add one entry; an ordinary error does not") {
    val s0 = ChatWindow.event(ChatWindowState.empty, LinkEvent.Malformed(LineReader.TooLongGraph))._1
    assertEquals(s0.log.map(_.text), Vector(ChatWindow.GraphTooLargeLine))
    val waiting = live.copy(pending = Some(1L), nextId = 2L, log = Vector.empty)
    val needed = ChatWindow.event(waiting,
      LinkEvent.Event(ChatEvent.Error(1L, "anthropic: not available", Some(s1), Some(ChatWindow.LoginNeededCode))))._1
    assertEquals(needed.log.map(_.text), Vector(ChatWindow.LoginNeededLine))
    val ordinary = ChatWindow.event(waiting, LinkEvent.Event(ChatEvent.Error(1L, "boom", Some(s1))))._1
    assertEquals(ordinary.log, Vector.empty)
  }

  test("the agent's connect and disconnect each add one entry naming agent.label, status untouched") {
    val up = ChatWindow.connected(ChatWindowState.empty)._1
    assertEquals(up.log.map(_.text), Vector("agent: connected"))
    assertEquals(up.status, None)
    val down = ChatWindow.event(up, LinkEvent.Disconnected)._1
    assertEquals(down.log.map(_.text), Vector("agent: connected", "agent: not enabled"))
    assertEquals(down.status, None)
  }

  test("lock (wipe) empties the log; lock (keep) and a new conversation (fresh) do not") {
    val s = ChatWindow.noted(ChatWindowState.empty, "a line")
    assertEquals(ChatWindow.lock(s, wipe = true)._1.log, Vector.empty)
    assertEquals(ChatWindow.lock(s, wipe = false)._1.log, s.log)
    val seeded = chatted.copy(log = Vector(StatusEntry(0L, "kept")))
    val gone = ChatWindow.event(seeded.copy(pending = Some(9L)), LinkEvent.Event(ChatEvent.Error(9L, "no session: s-1", Some(s1))))._1
    assertEquals(gone.log.map(_.text), Vector("kept"))
  }

  test("the Status root's rows are the log, newest first, collapsed by default") {
    val s = (0 until 3).foldLeft(ChatWindowState.empty)((a, i) => ChatWindow.noted(a, s"n$i"))
    assert(rowsOf(s).contains("▸ Status"), rowsOf(s))
    val header = SidebarTree.drawn(s.tree).last
    assertEquals(SidebarTree.node(header), SidebarTree.Node.Status())
    val opened = SidebarTree.expand(header).get
    val lines = SidebarTree.rows(opened, 40).filter(_.node.isInstanceOf[SidebarTree.Node.StatusLine]).map(_.text)
    assertEquals(lines, Vector("  n2", "  n1", "  n0"))
  }

  // ── Region damage ──

  private def bounds(d: Draw, f: CellFont): Rect = d match
    case Draw.Rect(x, y, w, h, _)   => Rect(x, y, w, h)
    case Draw.Text(x, y, s, _)      => Rect(x, y, s.length * f.w, f.h)
    case Draw.Glyphs(x, y, cs, _)   => Rect(x, y, cs.length * f.w, f.h)

  private def pixels(cells: Rect, f: CellFont): Rect = Rect(cells.x * f.w, cells.y * f.h, cells.w * f.w, cells.h * f.h)

  /** A state one step from `s`: an event, a key, a pointer press, a cue, or another state altogether. */
  private def stepped(s: ChatWindowState, cols: Int, rows: Int, sidebar: Int, input: Int): Gen[ChatWindowState] =
    val keys = Gen.oneOf(WidgetInput.Character('x'), WidgetInput.Backspace, WidgetInput.Left, WidgetInput.Up, WidgetInput.Down,
      WidgetInput.Submit, WidgetInput.Cancel)
    Gen.oneOf(
      text.map(t => ChatWindow.event(s.copy(pending = Some(5L)), text(5L, t))._1),
      Gen.const(ChatWindow.event(s, LinkEvent.Disconnected)._1),
      Gen.const(ChatWindow.event(s, LinkEvent.Event(ChatEvent.Connectors(ChatWindow.ConnectorsId, List(anthropic, fake))))._1),
      keys.map(k => ChatWindow.handle(s, WindowInput.Key(k), cols, rows, sidebar, input)._1),
      Gen.oneOf(WindowInput.FocusNext, WindowInput.NewLine, WindowInput.ClearInput, WindowInput.Extend(false))
        .map(ChatWindow.handle(s, _, cols, rows, sidebar, input)._1),
      Gen.zip(Gen.choose(0, cols), Gen.choose(0, rows))
        .map((c, r) => ChatWindow.pointer(s, WindowPointer.RightPress(c, r), cols, rows, sidebar, input)._1),
      text.map(ChatWindow.noted(s, _)),
      Gen.const(s.copy(activated = !s.activated)),
      Gen.const(s.copy(loginNeeded = !s.loginNeeded)),
      Gen.const(s.copy(scroll = s.scroll + 1)),
      Gen.const(s),
      state)

  property("every draw that differs between draws(prev) and draws(next) lies inside changed's rects") {
    val steps =
      for
        l     <- layout
        f     <- font
        s0    <- state
        s1    <- stepped(s0, l._1, l._2, l._3, l._4)
        s2    <- stepped(s1, l._1, l._2, l._3, l._4)
      yield (l, f, s0, s1, s2)
    forAll(steps) { case ((cols, rows, sidebar, input), f, s0, s1, s2) =>
      val r = ChatWindow.regions(cols, rows, sidebar, input)
      Vector(s0 -> s1, s1 -> s2, s0 -> s2).foreach { (prev, next) =>
        val a = ChatWindow.draws(prev, f, cols, rows, sidebar, input)
        val b = ChatWindow.draws(next, f, cols, rows, sidebar, input)
        val rects = ChatWindow.changed(prev, next, r).map(pixels(_, f))
        (a.diff(b) ++ b.diff(a)).foreach { d =>
          val at = bounds(d, f)
          assert(at.isEmpty || rects.exists(c => c.intersect(at).contains(at)), s"$d outside $rects")
        }
      }
    }
  }

  private val damageRegions = ChatWindow.regions(80, 25)

  test("a text event that does not wrap changes exactly the last body row") {
    val t = damageRegions.transcript
    val last = Rect(t.x, t.y + t.h - 1, t.w, 1)
    val next = ChatWindow.event(waiting, text(5L, "streamed"))._1
    assertEquals(ChatWindow.changed(waiting, next, damageRegions), Vector(last))
    assertEquals(ChatWindow.changed(next, ChatWindow.event(next, text(5L, " more"))._1, damageRegions), Vector(last))
  }

  test("a text event that wraps changes the occupied rows, not the empty row above them") {
    val t = damageRegions.transcript
    val one = ChatWindow.event(waiting, text(5L, "a" * (t.w - 2)))._1
    assertEquals(ChatWindow.transcriptRows(one, t).length, 1)
    val two = ChatWindow.event(one, text(5L, "bbbb"))._1
    assertEquals(ChatWindow.transcriptRows(two, t).length, 2)
    assertEquals(ChatWindow.changed(one, two, damageRegions), Vector(Rect(t.x, t.y + t.h - 2, t.w, 2)))
    val three = ChatWindow.event(two, text(5L, "c" * t.w))._1
    assertEquals(ChatWindow.transcriptRows(three, t).length, 3)
    assertEquals(ChatWindow.changed(two, three, damageRegions), Vector(Rect(t.x, t.y + t.h - 3, t.w, 3)))
  }

  test("a status row and the stats pane: the status is its own row, the stats pane the whole transcript region") {
    val t = damageRegions.transcript
    val said = ChatWindow.event(waiting, text(5L, "streamed"))._1
    val noted = said.copy(status = Some("a note"))
    // The status takes the last row and the body moves up by one: two rows, one run.
    assertEquals(ChatWindow.changed(said, noted, damageRegions), Vector(Rect(t.x, t.y + t.h - 2, t.w, 2)))
    val stats = said.copy(pane = ChatPane.ConnectorStats("fake"))
    assertEquals(ChatWindow.changed(said, stats, damageRegions), Vector(t))
    assertEquals(ChatWindow.changed(stats, said, damageRegions), Vector(t))
  }

  test("a keystroke changes the input rect only") {
    val next = ChatWindow.handle(waiting, WindowInput.Key(WidgetInput.Character('a')), 80, 25)._1
    assertEquals(ChatWindow.changed(waiting, next, damageRegions), Vector(damageRegions.input))
  }

  test("the sidebar's status line changes the sidebar rect only") {
    assertEquals(ChatWindow.changed(waiting, waiting.copy(loginNeeded = true), damageRegions), Vector(damageRegions.sidebar))
    val listed = ChatWindow.event(waiting, LinkEvent.Event(ChatEvent.Connectors(ChatWindow.ConnectorsId, List(fake))))._1
    assertEquals(ChatWindow.changed(waiting, listed, damageRegions), Vector(damageRegions.sidebar))
  }

  test("a configure is the full rect, whatever the states; an unchanged state is nothing; a menu is the full rect") {
    val full = Vector(Rect(0, 0, 100, 30))
    assertEquals(ChatWindow.changed(waiting, waiting, ChatWindow.regions(100, 30), damageRegions), full)
    assertEquals(ChatWindow.changed(waiting, waiting, damageRegions, damageRegions), Vector.empty)
    assertEquals(ChatWindow.changed(waiting, waiting.copy(queryBytes = 9L), damageRegions), Vector.empty)
    val menu = waiting.copy(menu = Some(LineMenu(LineId(0L, 0), 30, 3)))
    assertEquals(ChatWindow.changed(waiting, menu, damageRegions), Vector(Rect(0, 0, 80, 25)))
  }
