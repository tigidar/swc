package core.chat

import munit.FunSuite

import core.ipc.GraphNode

/** The line-to-node rule, one spec per clause of [[GraphRoots]]. */
class GraphRootsSpec extends FunSuite:

  private def map(t: Transcript, nodes: GraphNode*): Vector[Option[Long]] =
    val m = GraphRoots.of(t.lines, nodes.toList, identity)
    t.lines.map(l => m.get(l.id))

  private def user(id: Long, text: String) = GraphNode(id, "User", lines = text.split("\n", -1).toList)
  private def reply(id: Long)              = GraphNode(id, "Assistant", lines = List("r"))

  test("turns: lines before the first User line have no node; System and Note nodes are no line") {
    val t = Transcript.empty.append(0L, ChatRole.Agent, "intro").append(1L, ChatRole.User, "q").append(1L, ChatRole.Agent, "a")
    assertEquals(map(t, GraphNode(1L, "System"), GraphNode(2L, "Assistant"), user(3L, "q"), GraphNode(4L, "Note"), reply(5L)),
      Vector(None, Some(3L), Some(5L)))
  }

  test("pairing: by the User text, oldest first; a graph turn no line names is passed over") {
    val t = Transcript.empty.append(1L, ChatRole.User, "mine").append(1L, ChatRole.Agent, "a")
    assertEquals(map(t, user(10L, "theirs"), reply(11L), user(12L, "mine"), reply(13L)), Vector(Some(12L), Some(13L)))
  }

  test("pairing: the query in flight has no graph turn yet, so no node; identical texts pair in order") {
    val t = Transcript.empty.append(1L, ChatRole.User, "hi").append(1L, ChatRole.Agent, "a")
      .append(2L, ChatRole.User, "hi").append(2L, ChatRole.Agent, "b").append(3L, ChatRole.User, "hi")
    assertEquals(map(t, user(1L, "hi"), reply(2L), user(3L, "hi"), reply(4L)),
      Vector(Some(1L), Some(2L), Some(3L), Some(4L), None))
  }

  test("pairing: a multi-line query matches its node's lines joined; texts compare through norm") {
    val t = Transcript.empty.append(1L, ChatRole.User, "a\u0007\nb")
    val m = GraphRoots.of(t.lines, List(user(4L, "a\nb")), core.text.Sanitize.text)
    assertEquals(m.values.toList, List(4L))
    assertEquals(GraphRoots.of(t.lines, List(user(4L, "a\nb")), identity), Map.empty[LineId, Long])
  }

  test("inside a pair: every Agent line is the one Assistant; the k-th Tool line the k-th call or result; Error none") {
    val t = Transcript.empty.append(1L, ChatRole.User, "q").append(1L, ChatRole.Agent, "before")
      .append(1L, ChatRole.Tool, "[scala] 1").append(1L, ChatRole.Tool, "= 1").append(1L, ChatRole.Tool, "[scala] 2")
      .append(1L, ChatRole.Agent, "after").append(1L, ChatRole.Error, "limit")
    val nodes = List(user(20L, "q"), GraphNode(21L, "ToolCall"), GraphNode(22L, "ToolResult"), reply(23L))
    assertEquals(map(t, nodes*), Vector(Some(20L), Some(23L), Some(21L), Some(22L), None, Some(23L), None))
  }

  test("a failed query has no Assistant: its reply lines have no node") {
    val t = Transcript.empty.append(1L, ChatRole.User, "q").append(1L, ChatRole.Agent, "part").append(1L, ChatRole.Error, "boom")
    assertEquals(map(t, user(5L, "q")), Vector(Some(5L), None, None))
  }

  test("a pruned node stands for no line") {
    val t = Transcript.empty.append(1L, ChatRole.User, "q").append(1L, ChatRole.Agent, "a")
    assertEquals(map(t, user(5L, "q").copy(pruned = true), reply(6L)), Vector(None, Some(6L)))
  }

  test("a line the window dropped is simply absent; the survivors keep their nodes") {
    val t = Transcript.empty.append(1L, ChatRole.User, "q1").append(1L, ChatRole.Agent, "a")
      .append(2L, ChatRole.User, "q2").append(2L, ChatRole.Agent, "b").keepLast(3)
    assertEquals(map(t, user(1L, "q1"), reply(2L), user(3L, "q2"), reply(4L)), Vector(None, Some(3L), Some(4L)))
  }
