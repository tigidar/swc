package core.plugin

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class TickScheduleSpec extends ScalaCheckSuite:

  test("poll-interval-ms = 0 is never scheduled"):
    val (s, warnings) = TickSchedule.register(TickSchedule.Empty, "a", 0, 1000)
    assertEquals(s, TickSchedule.Empty)
    assertEquals(warnings, Nil)

  test("an interval below 100ms is raised to 100ms, one warning"):
    val (s, warnings) = TickSchedule.register(TickSchedule.Empty, "a", 10, 1000)
    assertEquals(s.next("a"), 1000 + TickSchedule.MinIntervalMs)
    assertEquals(warnings, List(s"a: poll-interval-ms 10 raised to ${TickSchedule.MinIntervalMs}"))

  test("a valid interval schedules next = now + interval, no warning"):
    val (s, warnings) = TickSchedule.register(TickSchedule.Empty, "a", 500, 1000)
    assertEquals(s.next("a"), 1500L)
    assertEquals(warnings, Nil)

  test("due returns names at or past their deadline, removed from the schedule"):
    val sched = TickSchedule(Map("a" -> 1000L, "b" -> 2000L, "c" -> 500L))
    val (due, rest) = sched.due(1000)
    assertEquals(due.sorted, List("a", "c"))
    assertEquals(rest.next, Map("b" -> 2000L))

  test("timeoutMs is -1 with no scheduled plugin"):
    assertEquals(TickSchedule.Empty.timeoutMs(0), -1)

  test("timeoutMs is 0 when a deadline has already passed"):
    val sched = TickSchedule(Map("a" -> 500L))
    assertEquals(sched.timeoutMs(1000), 0)

  test("timeoutMs is the ms to the earliest deadline"):
    val sched = TickSchedule(Map("a" -> 1500L, "b" -> 3000L))
    assertEquals(sched.timeoutMs(1000), 500)

  // ── Properties ───────────────────────────────────────────────────────

  private val genNext: Gen[Map[String, Long]] =
    Gen.listOf(Gen.zip(Gen.identifier, Gen.choose(0L, 100000L))).map(_.toMap)

  property("timeoutMs is >= 0 or exactly -1"):
    forAll(genNext, Gen.choose(0L, 100000L)): (next, now) =>
      val t = TickSchedule(next).timeoutMs(now)
      t == -1 || t >= 0

  property("due returns each plugin at most once per call"):
    forAll(genNext, Gen.choose(0L, 100000L)): (next, now) =>
      val (due, _) = TickSchedule(next).due(now)
      due.distinct.length == due.length

  property("due partitions exactly on the deadline: due <= now, remaining > now"):
    forAll(genNext, Gen.choose(0L, 100000L)): (next, now) =>
      val (due, rest) = TickSchedule(next).due(now)
      due.forall(name => next(name) <= now) && rest.next.values.forall(_ > now)
