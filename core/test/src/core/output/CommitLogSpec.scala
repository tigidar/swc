package core.output

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class CommitLogSpec extends ScalaCheckSuite:

  private val uhd = Some(CommitLog.Mode(3840, 2160, 60000))

  test("successful enable commit with a mode"):
    assertEquals(
      CommitLog.commitLine("HDMI-A-1", enabled = true, uhd, ok = true),
      "[compositor] output HDMI-A-1 commit enabled=1 mode=3840x2160@60000 -> ok")

  test("failed commit prints FAILED"):
    assertEquals(
      CommitLog.commitLine("HDMI-A-1", enabled = true, uhd, ok = false),
      "[compositor] output HDMI-A-1 commit enabled=1 mode=3840x2160@60000 -> FAILED")

  test("no mode in the state prints a dash"):
    assertEquals(
      CommitLog.commitLine("HEADLESS-1", enabled = false, None, ok = true),
      "[compositor] output HEADLESS-1 commit enabled=0 mode=- -> ok")

  test("post-commit state line reports wlroots' enabled flag and size"):
    assertEquals(CommitLog.stateLine("eDP-1", enabled = true, 3840, 2160),
      "[compositor] output eDP-1 state enabled=1 size=3840x2160")
    assertEquals(CommitLog.stateLine("HDMI-A-1", enabled = false, 0, 0),
      "[compositor] output HDMI-A-1 state enabled=0 size=0x0")

  test("frame commits: success with no prior failure prints nothing"):
    assertEquals(CommitLog.frameCommit("DP-1", 0, ok = true), (0, None))

  test("frame commits: the first failure prints one line"):
    assertEquals(CommitLog.frameCommit("DP-1", 0, ok = false),
      (1, Some("[compositor] output DP-1 frame commit FAILED")))

  test("frame commits: later failures in a run print nothing"):
    assertEquals(CommitLog.frameCommit("DP-1", 1, ok = false), (2, None))
    assertEquals(CommitLog.frameCommit("DP-1", 41, ok = false), (42, None))

  test("frame commits: the first success after a run prints the summary and resets"):
    assertEquals(CommitLog.frameCommit("DP-1", 42, ok = true),
      (0, Some("[compositor] output DP-1 frame commits FAILED 42 times")))

  property("a sequence of frame commits prints one line per failure run start and one per recovery"):
    forAll(Gen.listOf(Gen.oneOf(true, false))) { results =>
      val (_, lines) = results.foldLeft((0, Vector.empty[String])) { case ((n, acc), ok) =>
        val (n2, line) = CommitLog.frameCommit("X", n, ok)
        (n2, acc ++ line)
      }
      val runStarts = results.zip(true +: results).count { case (ok, prev) => !ok && prev }
      val recoveries = results.zip(true +: results).count { case (ok, prev) => ok && !prev }
      assertEquals(lines.size, runStarts + recoveries)
      // the summary count equals the length of the run it closes
      val runs = results.foldLeft(List(0)) { (acc, ok) =>
        if ok then (if acc.head > 0 then 0 :: acc else acc) else (acc.head + 1) :: acc.tail
      }.reverse.filter(_ > 0)
      val summaries = lines.filter(_.contains("times")).map(_.split(" ")(6).toInt)
      assertEquals(summaries.toList, runs.take(recoveries).toList)
    }
