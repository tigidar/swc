package core.chat

import scala.collection.immutable.VectorMap

import core.ipc.{GraphNode, GraphSnapshot}

/**
 * The node map the window keeps of its own session's `graph` (agentica-window design
 * §5 "Unbounded line", §6), so a harness that sends deltas (`graph-delta`) is followed
 * past the size one whole snapshot may have. `seq` is the number of the snapshot the map stands
 * at, `None` before the first and for a harness that numbers none. `nodes` keeps the order the
 * lines gave: a whole snapshot's own, a delta's new nodes after it (the harness's ids only grow,
 * and a node never leaves — a tombstone is `pruned`).
 */
final case class GraphState(seq: Option[Long], nodes: Map[Long, GraphNode]):
  /** The nodes in line order, what [[GraphRoots.of]] reads. */
  def ordered: List[GraphNode] = nodes.valuesIterator.toList

object GraphState:

  val empty: GraphState = GraphState(None, VectorMap.empty)

  /** The status line of a delta whose `base` is not the snapshot the map stands at. */
  val OutOfOrder = "graph: delta out of order"

  private def byId(nodes: List[GraphNode]): VectorMap[Long, GraphNode] = VectorMap.from(nodes.iterator.map(n => n.id -> n))

  /**
   * `prev` after the line `g`: a whole snapshot replaces it; a delta whose `base` is `prev.seq`
   * merges by node id (a changed node keeps its place, a new one goes last); so does any delta on a
   * map that stands at no snapshot (`seq` `None`: wiped on lock, or its whole snapshot dropped over
   * the cap), which then holds only the nodes that arrived since; a delta whose `base`
   * differs from a defined `seq` is `Left` and `prev` stands — the caller asks for a whole snapshot again.
   */
  def apply(prev: GraphState, g: GraphSnapshot): Either[String, GraphState] =
    if !g.delta then Right(GraphState(g.seq, byId(g.nodes)))
    else if prev.seq.isEmpty || g.base == prev.seq then Right(GraphState(g.seq, prev.nodes ++ byId(g.nodes)))
    else Left(OutOfOrder)
