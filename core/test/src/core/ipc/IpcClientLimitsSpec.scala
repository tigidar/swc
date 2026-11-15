package core.ipc

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen
import IpcClientLimits.*

// ── IpcClientLimits: the client cap and the line deadline ───────────────────

class IpcClientLimitsSpec extends ScalaCheckSuite:

  test("the 64th client is admitted, the 65th refused") {
    assertEquals(arrival(63, refusing = false), Arrival.Admit)
    assertEquals(arrival(64, refusing = false), Arrival.Refuse(logStart = true))
  }

  test("only the first refused connection starts the refusal line") {
    assertEquals(arrival(64, refusing = true), Arrival.Refuse(logStart = false))
  }

  test("a refusal ends when a close takes the socket under the cap") {
    assert(refusalEnds(63, refusing = true))
    assert(!refusalEnds(64, refusing = true))
  }

  test("a close under the cap with no refusal in progress ends nothing") {
    assert(!refusalEnds(0, refusing = false))
  }

  property("a client is expired exactly at the deadline, across the clock's wrap") {
    forAll(Gen.chooseNum(Int.MinValue, Int.MaxValue), Gen.chooseNum(0, 2 * LineDeadlineMs)) { (at, elapsed) =>
      val now = at + elapsed
      assertEquals(expired(Map("c" -> at), now), if elapsed >= LineDeadlineMs then Set("c") else Set.empty[String])
    }
  }

  test("expired names only the clients past the deadline") {
    assertEquals(expired(Map(1 -> 0, 2 -> 100, 3 -> 5000), 5000), Set(1))
  }

  test("no client waiting arms no timer") {
    assertEquals(nextWakeMs(Map.empty[Int, Int], 1234), None)
  }

  test("the timer is armed for the earliest deadline") {
    assertEquals(nextWakeMs(Map(1 -> 1000, 2 -> 3000), 2000), Some(4000))
  }

  test("a deadline already past wakes in 1 ms, not 0, which would disarm") {
    assertEquals(nextWakeMs(Map(1 -> 0), 9000), Some(1))
  }
