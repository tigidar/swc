package core.config

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

import core.output.OutputConfig.Json

/** `JsonOverlay.deep`, Nix `recursiveUpdate` semantics. */
class JsonOverlaySpec extends ScalaCheckSuite:

  private val empty = Json.Obj(Map.empty)

  private val scalar: Gen[Json] = Gen.oneOf(
    Gen.const(Json.Null),
    Gen.oneOf(true, false).map(Json.Bool(_)),
    Gen.choose(-5, 5).map(n => Json.Num(BigDecimal(n))),
    Gen.oneOf("a", "b", "c").map(Json.Str(_)),
    Gen.listOfN(2, Gen.choose(0, 3).map(n => Json.Num(BigDecimal(n)))).map(Json.Arr(_)))

  /**
   * Objects of one shape family: keys `o*` always hold objects, keys `s*`
   * never do, so no key meets an object in one tree and a scalar in another.
   */
  private def obj(depth: Int): Gen[Json.Obj] =
    for
      scalars <- Gen.someOf(List("s1", "s2", "s3"))
      objects <- if depth == 0 then Gen.const(Nil) else Gen.someOf(List("o1", "o2"))
      sv      <- Gen.listOfN(scalars.size, scalar)
      ov      <- Gen.listOfN(objects.size, obj(depth - 1))
    yield Json.Obj((scalars.zip(sv) ++ objects.zip(ov)).toMap)

  private val tree: Gen[Json.Obj] = obj(3)

  property("deep(b, {}) == b"):
    forAll(tree)(b => assertEquals(JsonOverlay.deep(b, empty), b))

  property("deep({}, o) == o"):
    forAll(tree)(o => assertEquals(JsonOverlay.deep(empty, o), o))

  property("deep(b, o) has every key of o, with o's value where o's is not an object"):
    forAll(tree, tree) { (b, o) =>
      val Json.Obj(merged) = JsonOverlay.deep(b, o): @unchecked
      o.fields.foreach { (k, v) =>
        assert(merged.contains(k), k)
        v match
          case _: Json.Obj => ()
          case _           => assertEquals(merged(k), v)
      }
    }

  property("deep(b, o) keeps every key of b o does not name"):
    forAll(tree, tree) { (b, o) =>
      val Json.Obj(merged) = JsonOverlay.deep(b, o): @unchecked
      b.fields.foreach((k, v) => if !o.fields.contains(k) then assertEquals(merged(k), v))
    }

  property("associative on objects"):
    forAll(tree, tree, tree) { (a, b, c) =>
      assertEquals(JsonOverlay.deep(JsonOverlay.deep(a, b), c), JsonOverlay.deep(a, JsonOverlay.deep(b, c)))
    }

  test("nested objects merge, scalars and arrays replace"):
    val base = Json.Obj(Map(
      "pointer" -> Json.Obj(Map("naturalScroll" -> Json.Bool(false), "accel" -> Json.Num(0))),
      "outputs" -> Json.Arr(List(Json.Num(1), Json.Num(2)))))
    val over = Json.Obj(Map(
      "pointer" -> Json.Obj(Map("naturalScroll" -> Json.Bool(true))),
      "outputs" -> Json.Arr(List(Json.Num(3)))))
    assertEquals(JsonOverlay.deep(base, over), Json.Obj(Map(
      "pointer" -> Json.Obj(Map("naturalScroll" -> Json.Bool(true), "accel" -> Json.Num(0))),
      "outputs" -> Json.Arr(List(Json.Num(3))))))

  test("an object meeting a scalar is replaced either way (recursiveUpdate)"):
    val o = Json.Obj(Map("x" -> Json.Num(1)))
    assertEquals(JsonOverlay.deep(Json.Obj(Map("k" -> o)), Json.Obj(Map("k" -> Json.Null))), Json.Obj(Map("k" -> Json.Null)))
    assertEquals(JsonOverlay.deep(Json.Obj(Map("k" -> Json.Num(2))), Json.Obj(Map("k" -> o))), Json.Obj(Map("k" -> o)))

  test("not associative once a key is an object in one tree and a scalar in another"):
    val a = Json.Obj(Map("x" -> Json.Obj(Map("y" -> Json.Num(1)))))
    val b = Json.Obj(Map("x" -> Json.Num(2)))
    val c = Json.Obj(Map("x" -> Json.Obj(Map("z" -> Json.Num(3)))))
    assertNotEquals(JsonOverlay.deep(JsonOverlay.deep(a, b), c), JsonOverlay.deep(a, JsonOverlay.deep(b, c)))

  test("a writer's deep(file, change) keeps strut's section"):
    val file   = Json.Obj(Map("strut" -> Json.Obj(Map("autohide" -> Json.Bool(true))), "gamma" -> Json.Num(1)))
    val change = Json.Obj(Map("gamma" -> Json.Num(BigDecimal("0.8"))))
    assertEquals(JsonOverlay.deep(file, change), Json.Obj(Map(
      "strut" -> Json.Obj(Map("autohide" -> Json.Bool(true))), "gamma" -> Json.Num(BigDecimal("0.8")))))
