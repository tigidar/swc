package core.chat

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

import core.ipc.{GraphNode, GraphSnapshot}

/** The kept node map: a whole snapshot replaces, a delta in order merges, any other is refused (a map at no snapshot takes any). */
class GraphStateSpec extends ScalaCheckSuite:

  private def user(id: Long, text: String) = GraphNode(id, "User", lines = List(text))
  private def reply(id: Long, text: String, pruned: Boolean = false) = GraphNode(id, "Assistant", pruned, List(text))
  private def full(seq: Option[Long], nodes: GraphNode*) = GraphSnapshot(nodes.toList, Nil, None, seq = seq)
  private def delta(base: Long, nodes: GraphNode*) =
    GraphSnapshot(nodes.toList, Nil, None, delta = true, base = Some(base), seq = Some(base + 1))

  test("a whole snapshot replaces the map and its seq, numbered or not") {
    val one = GraphState(GraphState.empty, full(Some(3L), user(1L, "q"), reply(2L, "a")))
    assertEquals(one.map(s => (s.seq, s.ordered)), Right((Some(3L), List(user(1L, "q"), reply(2L, "a")))))
    val two = GraphState(one.toOption.get, full(None, user(9L, "other")))
    assertEquals(two.map(s => (s.seq, s.ordered)), Right((None, List(user(9L, "other")))))
  }

  test("consecutive deltas merge: a new node goes last, a pruned flag flips, lines update, each in its place") {
    val start = GraphState(GraphState.empty, full(Some(1L), user(1L, "q"), reply(2L, "a"))).toOption.get
    val grown = GraphState(start, delta(1L, user(3L, "q2"), reply(4L, "a2")))
    assertEquals(grown.map(s => (s.seq, s.ordered)), Right((Some(2L), List(user(1L, "q"), reply(2L, "a"), user(3L, "q2"), reply(4L, "a2")))))
    val pruned = GraphState(grown.toOption.get, delta(2L, reply(2L, "a", pruned = true)))
    assertEquals(pruned.map(_.ordered), Right(List(user(1L, "q"), reply(2L, "a", pruned = true), user(3L, "q2"), reply(4L, "a2"))))
    val edited = GraphState(pruned.toOption.get, delta(3L, reply(4L, "a2 more")))
    assertEquals(edited.map(s => (s.seq, s.nodes(4L).lines, s.nodes(2L).pruned, s.nodes.size)), Right((Some(4L), List("a2 more"), true, 4)))
    val empty = GraphState(edited.toOption.get, delta(4L))
    assertEquals(empty.map(s => (s.seq, s.nodes)), Right((Some(5L), edited.toOption.get.nodes)))
  }

  test("a base other than a defined kept seq is Left, whichever side of it; so is a delta with no base") {
    val start = GraphState(GraphState.empty, full(Some(5L), user(1L, "q"))).toOption.get
    for base <- List(3L, 4L, 6L, 7L) do
      assertEquals(GraphState(start, delta(base, reply(2L, "a"))), Left(GraphState.OutOfOrder))
    assertEquals(GraphState(start, GraphSnapshot(Nil, Nil, None, delta = true, seq = Some(6L))), Left(GraphState.OutOfOrder))
  }

  test("a map at no snapshot takes the next delta as its base: its seq, its nodes only") {
    assertEquals(GraphState(GraphState.empty, delta(7L, user(10L, "q"), reply(11L, "a"))).map(s => (s.seq, s.ordered)),
      Right((Some(8L), List(user(10L, "q"), reply(11L, "a")))))
    // An unnumbered whole snapshot stands at no seq too: the delta merges into it.
    val unnumbered = GraphState(GraphState.empty, full(None, user(1L, "q"))).toOption.get
    assertEquals(GraphState(unnumbered, delta(0L, reply(2L, "a"))).map(s => (s.seq, s.ordered)),
      Right((Some(1L), List(user(1L, "q"), reply(2L, "a")))))
    // Taken as the base, the map follows the next delta in order and refuses a gap.
    val based = GraphState(GraphState.empty, delta(7L, user(10L, "q"))).toOption.get
    assertEquals(GraphState(based, delta(8L, reply(11L, "a"))).map(_.seq), Right(Some(9L)))
    assertEquals(GraphState(based, delta(9L, reply(11L, "a"))), Left(GraphState.OutOfOrder))
  }

  /** One step of the harness's conversation: nodes appended, pruned flags flipped, lines rewritten. */
  private def evolve(model: Vector[GraphNode]): Gen[Vector[GraphNode]] =
    for
      added   <- Gen.choose(0, 3)
      texts   <- Gen.listOfN(added, Gen.alphaNumStr)
      flips   <- Gen.someOf(model.indices)
      rewrite <- Gen.someOf(model.indices)
      word    <- Gen.alphaNumStr
    yield
      val changed = model.zipWithIndex.map { (n, i) =>
        val flipped = if flips.contains(i) then n.copy(pruned = !n.pruned) else n
        if rewrite.contains(i) then flipped.copy(lines = List(word)) else flipped
      }
      changed ++ texts.zipWithIndex.map((t, i) => GraphNode(model.length + i, if (model.length + i) % 2 == 0 then "User" else "Assistant", lines = List(t)))

  /** The models after each step, and whether the step goes out whole (true) or as a delta. */
  private val run: Gen[List[(Vector[GraphNode], Boolean)]] =
    def loop(model: Vector[GraphNode], left: Int): Gen[List[(Vector[GraphNode], Boolean)]] =
      if left == 0 then Gen.const(Nil)
      else
        for
          next  <- evolve(model)
          whole <- Gen.frequency(1 -> true, 4 -> false)
          rest  <- loop(next, left - 1)
        yield (next, whole) :: rest
    Gen.choose(1, 12).flatMap(loop(Vector.empty, _))

  property("a random sequence of (full, delta…) lines built from a model node map leaves the model, in its order") {
    forAll(run) { steps =>
      val (state, last, _) = steps.zipWithIndex.foldLeft((GraphState.empty, Vector.empty[GraphNode], true)) {
        case ((kept, before, first), ((model, whole), i)) =>
          val seq = i.toLong + 1
          val line =
            if whole || first then GraphSnapshot(model.toList, Nil, None, seq = Some(seq))
            else
              val was = before.iterator.map(n => n.id -> n).toMap
              GraphSnapshot(model.filter(n => !was.get(n.id).contains(n)).toList, Nil, None, delta = true, base = Some(seq - 1), seq = Some(seq))
          (GraphState(kept, line).fold(e => fail(s"step $i: $e"), identity), model, false)
      }
      assertEquals(state.ordered, last.toList)
      assertEquals(state.nodes, last.iterator.map(n => n.id -> n).toMap)
      assertEquals(state.seq, Some(steps.length.toLong))
    }
  }
