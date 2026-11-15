package core.launcher

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.{Arbitrary, Gen}

class PathSearchSpec extends ScalaCheckSuite:

  // ── Empty query ──────────────────────────────────────────────────────

  test("empty query ranks nothing") {
    assertEquals(PathSearch.rank(Vector("firefox", "foot", "htop"), ""), Vector.empty)
  }

  test("empty query ranks nothing even with no candidates") {
    assertEquals(PathSearch.rank(Vector.empty, ""), Vector.empty)
  }

  // ── Tiers ─────────────────────────────────────────────────────────────

  test("exact match ranks first") {
    val result = PathSearch.rank(Vector("fi", "firefox", "fire"), "fire")
    assertEquals(result.head, "fire")
  }

  test("prefix match ranks above substring match") {
    val result = PathSearch.rank(Vector("xterm-fox", "foxtrot"), "fox")
    assertEquals(result, Vector("foxtrot", "xterm-fox"))
  }

  test("substring match ranks above subsequence-only match") {
    // "fx" is a subsequence of "firefox" (f...i...r...e...f...o...x) but not
    // a substring; "a-fx-b" contains "fx" as a literal substring.
    val result = PathSearch.rank(Vector("firefox", "a-fx-b"), "fx")
    assertEquals(result, Vector("a-fx-b", "firefox"))
  }

  test("non-matching candidates are dropped") {
    assertEquals(PathSearch.rank(Vector("htop", "vim"), "zzz"), Vector.empty)
  }

  test("ties within a tier break lexicographically") {
    val result = PathSearch.rank(Vector("fizz", "fish", "find"), "fi")
    assertEquals(result, Vector("find", "fish", "fizz"))
  }

  // ── The load-bearing property ────────────────────────────────────────

  private val nonEmptyAlnum: Gen[String] =
    Gen.nonEmptyListOf(Gen.alphaNumChar).map(_.mkString)

  given Arbitrary[String] = Arbitrary(nonEmptyAlnum)

  property("the top result for query q always contains q as a subsequence") {
    forAll(Gen.listOf(nonEmptyAlnum), nonEmptyAlnum) { (candidates, query) =>
      val result = PathSearch.rank(candidates.toVector, query)
      result.headOption.forall(top => isSubsequence(top, query))
    }
  }

  private def isSubsequence(s: String, query: String): Boolean =
    var si = 0
    var qi = 0
    while si < s.length && qi < query.length do
      if s(si) == query(qi) then qi += 1
      si += 1
    qi == query.length
