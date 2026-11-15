package core.chat

import core.ipc.GraphNode

/**
 * Which `graph` node a transcript line is (agentica-window design §6), so a
 * bookmark's `roots` are node ids and never [[LineId]]s.
 *
 * The harness logs a query as one turn of consecutive nodes once it ends (`Serve.logTurn`):
 * `User`, every answered tool round as `ToolCall` then `ToolResult`, then one `Assistant` with
 * the whole reply unless the query failed. The rule:
 *
 *  - Turns. The transcript splits at its `User` lines, the graph's chat nodes (`User`,
 *    `Assistant`, `ToolCall`, `ToolResult`; `System` and `Note` are no line) at its `User`
 *    nodes. Lines before the first `User` line belong to no turn.
 *  - Pairing. Oldest first, a transcript turn pairs with the first graph turn after the last
 *    paired one whose `User` text is its `User` line's text (both through `norm`). A turn with
 *    no such graph turn pairs with nothing: the query in flight, one the harness never logged.
 *    A graph turn no transcript turn names (another client's, a pruned one the window loaded
 *    without) is passed over.
 *  - Inside a pair. The `User` line is the `User` node; every `Agent` line is the `Assistant`
 *    node (the harness joins the reply's text into one); the k-th `Tool` line is the k-th
 *    `ToolCall`/`ToolResult` node in order; an `Error` line is the window's own, no node.
 *  - A line whose node is `pruned` has none.
 */
object GraphRoots:

  private val ChatNodes = Set("User", "Assistant", "ToolCall", "ToolResult")

  /** Groups each starting at an element `isUser` holds for; the elements before the first are dropped. */
  private def turns[A](xs: Vector[A])(isUser: A => Boolean): Vector[Vector[A]] =
    xs.foldLeft(Vector.empty[Vector[A]]) { (acc, x) =>
      if isUser(x) then acc :+ Vector(x)
      else if acc.isEmpty then acc
      else acc.init :+ (acc.last :+ x)
    }

  /** One paired turn: the `User` line's node first, then the rest by the rule above. */
  private def within(shown: Vector[TranscriptLine], graph: Vector[GraphNode]): Vector[(TranscriptLine, GraphNode)] =
    val reply = graph.find(_.role == "Assistant")
    val tools = shown.filter(_.role == ChatRole.Tool).zip(graph.filter(n => n.role == "ToolCall" || n.role == "ToolResult"))
    (shown.head, graph.head) +: (shown.filter(_.role == ChatRole.Agent).flatMap(l => reply.map(l -> _)) ++ tools)

  /** Every line of `lines` that has a live node in `nodes`, to that node's id. */
  def of(lines: Vector[TranscriptLine], nodes: List[GraphNode], norm: String => String): Map[LineId, Long] =
    val graph = turns(nodes.toVector.filter(n => ChatNodes(n.role)))(_.role == "User")
    val keys  = graph.map(t => norm(t.head.lines.mkString("\n")))
    val (_, pairs) = turns(lines)(_.role == ChatRole.User).foldLeft((0, Vector.empty[(TranscriptLine, GraphNode)])) {
      case ((from, acc), shown) =>
        val at = keys.indexOf(norm(shown.head.text), from)
        if at < 0 then (from, acc) else (at + 1, acc ++ within(shown, graph(at)))
    }
    pairs.iterator.collect { case (l, n) if !n.pruned => l.id -> n.id }.toMap
