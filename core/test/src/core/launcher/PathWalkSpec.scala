package core.launcher

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

/** The step's cut and the first-in-`$PATH` order. */
class PathWalkSpec extends ScalaCheckSuite:

  private final case class Run(names: Vector[String], delivered: Vector[Vector[String]], lists: List[String], accepts: Vector[Int])

  /** Runs a walk to its end over a fake tree; an entry is an executable unless its name starts with `-`. */
  private def run(path: String, tree: Map[String, Vector[String]]): Run =
    var walk      = PathWalk.start[String](path)
    var delivered = Vector.empty[Vector[String]]
    var lists     = List.empty[String]
    var accepts   = Vector.empty[Int]
    while !walk.done do
      var listed = 0
      var stats  = 0
      val st = walk.step(
        d =>
          listed += 1
          lists = lists :+ d
          tree.getOrElse(d, Vector.empty),
        e =>
          stats += 1
          Option.when(!e.startsWith("-"))(e)
      )
      assert(listed <= 1, s"a step listed $listed directories")
      walk = st.walk
      accepts = accepts :+ stats
      if st.dirEnded then delivered = delivered :+ walk.names
    Run(walk.names, delivered, lists, accepts)

  /** The old one-shot scan's result: the reference for the order rule. */
  private def oneShot(path: String, tree: Map[String, Vector[String]]): Vector[String] =
    val seen = scala.collection.mutable.LinkedHashSet.empty[String]
    path.split(":").foreach(d => if d.nonEmpty then tree.getOrElse(d, Vector.empty).filterNot(_.startsWith("-")).foreach(seen += _))
    seen.toVector

  private val genTree: Gen[(List[String], Map[String, Vector[String]])] =
    for
      dirs    <- Gen.choose(0, 5).flatMap(n => Gen.listOfN(n, Gen.oneOf("/a", "/b", "/c", "/d", "/missing", "")))
      sizes   <- Gen.listOfN(4, Gen.oneOf(0, 1, 63, 64, 65, 128, 200))
      entries <- Gen.sequence[List[Vector[String]], Vector[String]](sizes.map(n =>
                   Gen.listOfN(n, Gen.choose(0, 300).map(i => if i % 7 == 0 then s"-$i" else s"n$i")).map(_.toVector)))
    yield (dirs, List("/a", "/b", "/c", "/d").zip(entries).toMap)

  property("the names equal the one-shot scan's, in first-in-$PATH order") {
    forAll(genTree) { (dirs, tree) =>
      val path = dirs.mkString(":")
      assertEquals(run(path, tree).names, oneShot(path, tree))
    }
  }

  property("no step makes more than StepEntries accept calls, and every entry gets one") {
    forAll(genTree) { (dirs, tree) =>
      val r = run(dirs.mkString(":"), tree)
      assert(r.accepts.forall(_ <= PathWalk.StepEntries), r.accepts)
      assertEquals(r.accepts.sum, dirs.filter(_.nonEmpty).map(tree.getOrElse(_, Vector.empty).length).sum)
    }
  }

  property("each $PATH entry is listed once, in order, and delivers once with the names so far") {
    forAll(genTree) { (dirs, tree) =>
      val nonEmpty = dirs.filter(_.nonEmpty)
      val r        = run(dirs.mkString(":"), tree)
      assertEquals(r.lists, nonEmpty)
      val expected = nonEmpty.indices.map(i => oneShot(nonEmpty.take(i + 1).mkString(":"), tree)).toVector
      assertEquals(r.delivered, expected)
    }
  }

  test("a directory of 64 entries ends in its one step; 65 take two") {
    val full = Vector.tabulate(64)(i => s"n$i")
    assertEquals(run("/a", Map("/a" -> full)).accepts, Vector(64))
    assertEquals(run("/a", Map("/a" -> (full :+ "n64"))).accepts, Vector(64, 1))
  }

  test("an empty or colon-only PATH is done at the start, and a step then does nothing") {
    assert(PathWalk.start[String]("").done)
    assert(PathWalk.start[String](":::").done)
    val walk = PathWalk.start[String]("")
    val st   = walk.step(_ => fail("listed"), _ => fail("stat"))
    assertEquals(st, PathWalk.Step(walk, false))
  }

  test("a duplicate across directories stays at its first place") {
    val r = run("/a:/b", Map("/a" -> Vector("x", "y"), "/b" -> Vector("z", "x")))
    assertEquals(r.names, Vector("x", "y", "z"))
    assertEquals(r.delivered, Vector(Vector("x", "y"), Vector("x", "y", "z")))
  }
