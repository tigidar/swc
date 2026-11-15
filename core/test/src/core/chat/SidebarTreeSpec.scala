package core.chat

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*
import zipper.tree.*

import core.agent.LinkEvent
import core.chat.SidebarTree.Node
import core.ipc.{AgentCodec, ChatEvent, ConnectorItem, ConnectorUsage, SessionItem}
import core.widget.CellFont

/** The explorer tree: moves stay inside it, rows list what it holds and nothing of a secret. */
class SidebarTreeSpec extends ScalaCheckSuite:

  private val anthropic = ConnectorItem("anthropic", "claude-code", None, true, ConnectorUsage(1L, 2L))
  private val fake = ConnectorItem("fake", "api-key", Some("ab12cd"), false)
  private val tree = SidebarTree.rebuild(SidebarTree.initial, Vector(Node.Connector(anthropic), Node.Connector(fake, active = true)),
    Vector(Node.Conversation("w0", "one", current = true), Node.Conversation("c-1", "two", stored = true)))
  private def texts(l: Loc[Node], width: Int = 40) = SidebarTree.rows(l, width).map(_.text)

  private val move: Gen[Loc[Node] => Option[Loc[Node]]] =
    Gen.oneOf(SidebarTree.next, SidebarTree.prev, SidebarTree.expand, SidebarTree.collapse)

  test("rows: headers with their markers, children indented, every connector once, the cursor's row flagged") {
    assertEquals(texts(tree), Vector("▾ Connectors", "  + anthropic (claude-code)", "  - fake ab12cd", "▾ Conversations", "  one", "  two", "▾ Agents", "▸ Status"))
    assertEquals(SidebarTree.rows(tree, 40).filter(_.cursor).map(_.text), Vector("▾ Connectors"))
    assertEquals(SidebarTree.rows(tree, 40).filter(_.active).map(_.text), Vector("  - fake ab12cd", "  one"))
    assertEquals(texts(tree, 6), Vector("▾ Conn", "  + an", "  - fa", "▾ Conv", "  one", "  two", "▾ Agen", "▸ Stat"))
  }

  test("next and prev walk the drawn rows and stop at both ends") {
    val walked = Iterator.iterate(Option(tree))(_.flatMap(SidebarTree.next)).takeWhile(_.isDefined).flatten.toVector
    assertEquals(walked.map(SidebarTree.node), SidebarTree.drawn(tree).map(SidebarTree.node))
    assertEquals(walked.length, 8)
    val back = Iterator.iterate(Option(walked.last))(_.flatMap(SidebarTree.prev)).takeWhile(_.isDefined).flatten.toVector
    assertEquals(back.reverse, walked)
    assertEquals(SidebarTree.prev(tree), None)
  }

  test("collapse hides the children and next skips them; a child collapses to its header; expand comes back and goes down") {
    val shut = SidebarTree.collapse(tree).get
    assertEquals(texts(shut), Vector("▸ Connectors", "▾ Conversations", "  one", "  two", "▾ Agents", "▸ Status"))
    assertEquals(SidebarTree.next(shut).map(SidebarTree.node), Some(Node.Conversations()))
    assertEquals(SidebarTree.collapse(shut), None)
    val open = SidebarTree.expand(shut).get
    assertEquals(open, tree)
    assertEquals(SidebarTree.expand(tree).map(SidebarTree.node), Some(Node.Connector(anthropic)))
    assertEquals(SidebarTree.expand(tree).flatMap(SidebarTree.collapse), Some(tree))
    assertEquals(SidebarTree.toggle(tree), shut)
    val past = SidebarTree.collapse(SidebarTree.next(SidebarTree.next(SidebarTree.next(tree).get).get).get).get
    assertEquals(SidebarTree.node(past), Node.Conversations(false))
    assertEquals(SidebarTree.prev(past).map(SidebarTree.node), Some(Node.Connector(fake, active = true)))
  }

  property("any walk stays on a drawn row, and never moves off the tree it started on") {
    forAll(Gen.listOf(move)) { moves =>
      val end = moves.foldLeft(tree)((l, m) => m(l).getOrElse(l))
      val drawn = SidebarTree.drawn(end)
      drawn.contains(end) && SidebarTree.node(end) != Node.Root && SidebarTree.rows(end, 40).count(_.cursor) == 1
    }
  }

  test("rebuild keeps the expansion and the cursor's node; a node gone puts it on its section's header") {
    val shut = SidebarTree.collapse(tree).get
    val on = SidebarTree.next(SidebarTree.next(SidebarTree.next(shut).get).get).get
    assertEquals(SidebarTree.node(on), Node.Conversation("c-1", "two", stored = true))
    val same = SidebarTree.rebuild(on, Vector(Node.Connector(fake)), Vector(Node.Conversation("c-1", "renamed", stored = true)))
    assertEquals(SidebarTree.node(same), Node.Conversation("c-1", "renamed", stored = true))
    assertEquals(texts(same).head, "▸ Connectors")
    val gone = SidebarTree.rebuild(on, Vector.empty, Vector.empty)
    assertEquals(SidebarTree.node(gone), Node.Conversations())
    val noConnector = SidebarTree.rebuild(SidebarTree.next(tree).get, Vector.empty, Vector.empty)
    assertEquals(SidebarTree.node(noConnector), Node.Connectors())
  }

  test("the sidebar's text holds the five wire fields and nothing else a line carried") {
    val line = """{"type":"connectors","id":1,"items":[{"id":"openai","mode":"api-key","fp":"ab12cd","available":true,"usage":{"prompt":1,"completion":2},""" +
      """"key":"sk-ant-SECRET","token":"tok-SECRET","path":"/run/SECRET"}]}"""
    val items = AgentCodec.parseEvent(line) match
      case Right(ChatEvent.Connectors(_, is, _)) => is
      case other => fail(s"not connectors: $other")
    assertEquals(items.map(_.productArity), List(5))
    val at = SidebarTree.rebuild(SidebarTree.initial, items.toVector.map(Node.Connector(_)), Vector.empty)
    val s = ChatWindowState(connectors = items.toVector, tree = at, pane = ChatPane.ConnectorStats("openai"))
    val all = texts(at, 200) ++ ChatWindow.statsLines(s, "openai")
    assert(!all.exists(_.contains("SECRET")), all)
    assert(all.exists(_.contains("ab12cd")), all)
  }

  // ── The Agents root ──

  private val one = Node.Session("s-1", "fake", "one", "idle", current = true)
  private val twoIdle = Node.Session("s-2", "anthropic", "two", "idle")
  private val two = Node.Session("s-2", "anthropic", "two", "busy")
  private val three = Node.Session("s-3", "fake", "three", "closed")
  private val agents = SidebarTree.rebuild(SidebarTree.initial, Vector(Node.Connector(fake)),
    Vector(Node.SessionGroup("s-1", "fake", "one", current = true), Node.Conversation("w0", "first", current = true, session = Some("s-1")),
      Node.Conversation("c-1", "stored", stored = true)),
    Vector(one, two, three))

  test("Agents: the third root; every session once, state marker and connector on its row, the current one flagged") {
    assertEquals(texts(agents), Vector("▾ Connectors", "  - fake ab12cd", "▾ Conversations", "  one", "    first", "  stored",
      "▾ Agents", "  . one fake", "  * two anthropic", "  x three fake", "▸ Status"))
    assertEquals(SidebarTree.rows(agents, 40).filter(_.active).map(_.text), Vector("  one", "    first", "  . one fake"))
    assertEquals(SidebarTree.rows(agents, 40).map(_.node).collect { case n: Node.Session => n }, Vector(one, two, three))
    val odd = Node.Session("s", "c\n\u0007", "t\u001b[1m\nx", "weird")
    assertEquals(texts(SidebarTree.rebuild(SidebarTree.initial, Vector.empty, Vector.empty, Vector(odd))).init.last, "  ? t[1m x c ")
  }

  test("Agents: next walks into it and stops at its end; it folds; rebuild keeps its fold and the cursor's session") {
    val walked = Iterator.iterate(Option(agents))(_.flatMap(SidebarTree.next)).takeWhile(_.isDefined).flatten.toVector
    assertEquals(walked.map(SidebarTree.node), SidebarTree.drawn(agents).map(SidebarTree.node))
    assertEquals(SidebarTree.node(walked(9)), three)
    assertEquals(SidebarTree.node(walked.last), Node.Status())
    assertEquals(SidebarTree.next(walked.last), None)
    val back = Iterator.iterate(Option(walked.last))(_.flatMap(SidebarTree.prev)).takeWhile(_.isDefined).flatten.toVector
    assertEquals(back.reverse, walked)
    val header = walked(6)
    val shut = SidebarTree.collapse(header).get
    assertEquals(texts(shut).init.last, "▸ Agents")
    assertEquals(SidebarTree.node(SidebarTree.next(shut).get), Node.Status())
    assertEquals(SidebarTree.expand(shut).get, header)
    assertEquals(SidebarTree.toggle(header), shut)
    val kept = SidebarTree.rebuild(shut, Vector.empty, Vector.empty, Vector(one))
    assertEquals(texts(kept).init.last, "▸ Agents")
    val on = walked(8)
    assertEquals(SidebarTree.node(SidebarTree.rebuild(on, Vector.empty, Vector.empty, Vector(twoIdle))), twoIdle)
    assertEquals(SidebarTree.node(SidebarTree.rebuild(on, Vector.empty, Vector.empty, Vector(one))), Node.Agents())
    assertEquals(SidebarTree.node(SidebarTree.rebuild(walked(3), Vector.empty, Vector.empty, Vector(one))), Node.Conversations())
  }

  property("any walk over the four roots stays on a drawn row") {
    forAll(Gen.listOf(move)) { moves =>
      val end = moves.foldLeft(agents)((l, m) => m(l).getOrElse(l))
      SidebarTree.drawn(end).contains(end) && SidebarTree.node(end) != Node.Root && SidebarTree.rows(end, 40).count(_.cursor) == 1
    }
  }

  // ── The Bookmarks root ──

  private val mark1 = Node.Bookmark("bookmark-1", List(7003L))
  private val mark2 = Node.Bookmark("b\u001b[1m\nx", List(1L, 2L))
  private val marked = SidebarTree.rebuild(SidebarTree.initial, Vector(Node.Connector(fake)),
    Vector(Node.Conversation("w0", "first", current = true)), Vector(one), Some(Vector(mark1, mark2)))

  test("Bookmarks: between Conversations and Agents, name sanitised and root count on its row; None draws no root") {
    assertEquals(texts(marked), Vector("▾ Connectors", "  - fake ab12cd", "▾ Conversations", "  first",
      "▾ Bookmarks", "  bookmark-1 (1)", "  b[1m x (2)", "▾ Agents", "  . one fake", "▸ Status"))
    assertEquals(texts(SidebarTree.rebuild(marked, Vector(Node.Connector(fake)), Vector.empty, Vector.empty, Some(Vector.empty))),
      Vector("▾ Connectors", "  - fake ab12cd", "▾ Conversations", "▾ Bookmarks", "▾ Agents", "▸ Status"))
    assert(!texts(SidebarTree.rebuild(marked, Vector.empty, Vector.empty, Vector(one))).exists(_.contains("Bookmarks")))
  }

  test("Bookmarks: next and prev walk through it; it folds; rebuild keeps its fold and the cursor's bookmark") {
    val walked = Iterator.iterate(Option(marked))(_.flatMap(SidebarTree.next)).takeWhile(_.isDefined).flatten.toVector
    assertEquals(walked.map(SidebarTree.node), SidebarTree.drawn(marked).map(SidebarTree.node))
    assertEquals(walked.map(SidebarTree.node).slice(4, 8), Vector(Node.Bookmarks(), mark1, mark2, Node.Agents()))
    val back = Iterator.iterate(Option(walked.last))(_.flatMap(SidebarTree.prev)).takeWhile(_.isDefined).flatten.toVector
    assertEquals(back.reverse, walked)
    val header = walked(4)
    val shut = SidebarTree.collapse(header).get
    assertEquals(texts(shut).slice(4, 6), Vector("▸ Bookmarks", "▾ Agents"))
    assertEquals(SidebarTree.node(SidebarTree.next(shut).get), Node.Agents())
    assertEquals(SidebarTree.node(SidebarTree.prev(walked(7)).get), mark2)
    assertEquals(SidebarTree.node(SidebarTree.prev(SidebarTree.next(shut).get).get), Node.Bookmarks(false))
    assertEquals(SidebarTree.expand(shut).get, header)
    assertEquals(SidebarTree.toggle(header), shut)
    assertEquals(SidebarTree.collapse(walked(5)).map(SidebarTree.node), Some(Node.Bookmarks()))
    val kept = SidebarTree.rebuild(shut, Vector.empty, Vector.empty, Vector(one), Some(Vector(mark1)))
    assert(texts(kept).contains("▸ Bookmarks"), texts(kept))
    assertEquals(SidebarTree.node(SidebarTree.rebuild(walked(6), Vector.empty, Vector.empty, Vector.empty, Some(Vector(mark2, mark1)))), mark2)
    assertEquals(SidebarTree.node(SidebarTree.rebuild(walked(6), Vector.empty, Vector.empty, Vector.empty, Some(Vector(mark1)))),
      Node.Bookmarks())
  }

  property("any walk over the five roots stays on a drawn row") {
    forAll(Gen.listOf(move)) { moves =>
      val end = moves.foldLeft(marked)((l, m) => m(l).getOrElse(l))
      SidebarTree.drawn(end).contains(end) && SidebarTree.node(end) != Node.Root && SidebarTree.rows(end, 40).count(_.cursor) == 1
    }
  }

  // ── Home/End ──

  test("first/last: the first row and the last drawn row, with every root open and with every root shut; idempotent") {
    val status = Vector(Node.StatusLine(1L, "second"), Node.StatusLine(0L, "first"))
    val full = SidebarTree.rebuild(tree, Vector(Node.Connector(anthropic), Node.Connector(fake, active = true)),
      Vector(Node.Conversation("w0", "one", current = true)), Vector(Node.Session("s-1", "fake", "one", "idle")),
      Some(Vector(Node.Bookmark("bookmark-1", List(7L)))), status)
    val open = SidebarTree.toggle(SidebarTree.drawn(full).last) // Status is shut by default
    assertEquals(texts(open).count(_.startsWith("▾")), 5)
    val shut = (1 to 4).foldLeft(SidebarTree.collapse(SidebarTree.first(open)).get)((l, _) =>
      SidebarTree.collapse(SidebarTree.next(l).get).get)
    assertEquals(texts(shut), Vector("▸ Connectors", "▸ Conversations", "▸ Bookmarks", "▸ Agents", "▸ Status"))
    for t <- Vector(open, shut); from <- SidebarTree.drawn(t) do
      val (top, end) = (SidebarTree.first(from), SidebarTree.last(from))
      assertEquals(top, SidebarTree.drawn(t).head)
      assertEquals(end, SidebarTree.drawn(t).last)
      assertEquals(texts(top), texts(t)) // expansion kept
      assertEquals(SidebarTree.first(top), top)
      assertEquals(SidebarTree.last(end), end)
      assertEquals((SidebarTree.prev(top), SidebarTree.next(end)), (None, None))
    assertEquals(SidebarTree.node(SidebarTree.first(open)), Node.Connectors(true))
    assertEquals(SidebarTree.node(SidebarTree.last(open)), status.last)
    assertEquals(SidebarTree.node(SidebarTree.last(shut)), Node.Status(false))
    // The last root shut under open ones: End is its header, not a row above it.
    assertEquals(SidebarTree.node(SidebarTree.last(full)), Node.Status(false))
    assertEquals(SidebarTree.last(SidebarTree.initial), SidebarTree.drawn(SidebarTree.initial).last)
  }

  // ── The Status root ──

  private val line1 = Node.StatusLine(1L, "second")
  private val line0 = Node.StatusLine(0L, "first")
  private val logged = SidebarTree.rebuild(SidebarTree.initial, Vector.empty, Vector.empty, status = Vector(line1, line0))

  test("Status: the last root, always present, collapsed by default; rows kept in the order given") {
    assertEquals(texts(logged), Vector("▾ Connectors", "▾ Conversations", "▾ Agents", "▸ Status"))
    val opened = SidebarTree.toggle(SidebarTree.drawn(logged).last)
    assertEquals(texts(opened), Vector("▾ Connectors", "▾ Conversations", "▾ Agents", "▾ Status", "  second", "  first"))
  }

  test("Status: next and prev walk through it; it folds; rebuild keeps its fold and the cursor's line") {
    val opened = SidebarTree.toggle(SidebarTree.drawn(logged).last)
    val rows = SidebarTree.drawn(opened).map(SidebarTree.node)
    assertEquals(rows.slice(3, 6), Vector(Node.Status(true), line1, line0))
    val header = SidebarTree.drawn(opened)(3)
    assertEquals(SidebarTree.prev(SidebarTree.drawn(opened)(5)).map(SidebarTree.node), Some(line1))
    val shut = SidebarTree.collapse(header).get
    assertEquals(texts(shut).last, "▸ Status")
    assertEquals(SidebarTree.next(shut), None)
    assertEquals(SidebarTree.expand(shut).get, header)
    assertEquals(SidebarTree.toggle(header), shut)
    val on = SidebarTree.drawn(opened)(4)
    assertEquals(SidebarTree.node(on), line1)
    assertEquals(SidebarTree.node(SidebarTree.rebuild(on, Vector.empty, Vector.empty,
      status = Vector(Node.StatusLine(2L, "newest"), line1, line0))), line1)
    assertEquals(SidebarTree.node(SidebarTree.rebuild(on, Vector.empty, Vector.empty, status = Vector(line0))), Node.Status(true))
  }

  property("any walk over the Status root's rows stays on a drawn row") {
    forAll(Gen.listOf(move)) { moves =>
      val opened = SidebarTree.toggle(SidebarTree.drawn(logged).last)
      val end = moves.foldLeft(opened)((l, m) => m(l).getOrElse(l))
      SidebarTree.drawn(end).contains(end) && SidebarTree.node(end) != Node.Root && SidebarTree.rows(end, 40).count(_.cursor) == 1
    }
  }

  test("the session rows hold the five wire fields and nothing else a line carried") {
    val line = """{"type":"sessions","id":-4,"items":[{"id":"s-1","connector":"openai","title":"t","state":"idle","usage":{"prompt":1,"completion":2},""" +
      """"key":"sk-ant-SECRET","token":"tok-SECRET","path":"/run/SECRET"}]}"""
    val items = AgentCodec.parseEvent(line) match
      case Right(ChatEvent.Sessions(_, is, _)) => is
      case other => fail(s"not sessions: $other")
    assertEquals(items.map(_.productArity), List(5))
    assertEquals(items.head, SessionItem("s-1", "openai", "t", "idle", ConnectorUsage(1L, 2L)))
    val s = ChatWindow.event(ChatWindowState(), LinkEvent.Event(ChatEvent.Sessions(ChatWindow.SessionsId, items)))._1
    val all = texts(s.tree, 200)
    assert(!all.exists(_.contains("SECRET")), all)
    assert(all.contains("  . t openai"), all)
  }

  test("untrusted names are one clean row") {
    val odd = ConnectorItem("a\u001b[31m\nb", "m\u0007", None, true)
    val at = SidebarTree.rebuild(SidebarTree.initial, Vector(Node.Connector(odd)), Vector(Node.Conversation("c", "x\ny\u0085", stored = true)))
    assertEquals(texts(at).slice(1, 2), Vector("  + a[31m b (m)"))
    assertEquals(texts(at).dropRight(2).last, "  x y")
  }

  test("forFont: the markers and the dash the cell fonts lack have a stand-in; the rest is untouched") {
    val has = CellFont.Spleen16x32.has
    assertEquals(SidebarTree.forFont("▾ a ▸ b — é", has), "v a > b - é")
    assertEquals(SidebarTree.forFont("▾", _ => true), "▾")
  }
