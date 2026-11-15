package core.plugin

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class PluginLifeSpec extends ScalaCheckSuite:

  private val policy = LifePolicy(recycleAfter = 3, maxAttempts = 3, windowMs = 60000, backoffMs = 5000)

  private def hasPlaceholder(actions: List[PluginAction]): Boolean =
    actions.exists { case PluginAction.ShowPlaceholder(_) => true; case _ => false }

  // ── Examples ─────────────────────────────────────────────────────────

  test("a failure from Running enters Failed with ShowPlaceholder and Log"):
    val (s, actions) = PluginLife.step(PluginState.Running(0), PluginEvent.Trapped("boom"), 1000, policy)
    assertEquals(s, PluginState.Failed("boom", 0, 1000, 1000 + policy.backoffMs))
    assert(hasPlaceholder(actions))
    assert(actions.contains(PluginAction.Log("boom")))

  test("Recycle is emitted exactly once per recycleAfter consecutive Rendered"):
    val s0 = PluginState.Running(0)
    val (s1, a1) = PluginLife.step(s0, PluginEvent.Rendered, 0, policy)
    val (s2, a2) = PluginLife.step(s1, PluginEvent.Rendered, 0, policy)
    val (s3, a3) = PluginLife.step(s2, PluginEvent.Rendered, 0, policy)
    assertEquals(List(a1, a2, a3), List(Nil, Nil, List(PluginAction.Recycle)))
    assertEquals(s3, PluginState.Running(0))

  test("recycleAfter = 0 disables recycling"):
    val never = policy.copy(recycleAfter = 0)
    val s = (1 to 10000).foldLeft(PluginState.Running(0)) { (st, _) => PluginLife.step(st, PluginEvent.Rendered, 0, never)._1 }
    assertEquals(s, PluginState.Running(10000))

  test("RetryDue before retryAtMs is a no-op"):
    val f = PluginState.Failed("x", 0, 1000, 6000)
    assertEquals(PluginLife.step(f, PluginEvent.RetryDue, 2000, policy), (f, Nil))

  test("RetryDue at/after retryAtMs emits Recycle + Retry while attempts remain"):
    val f = PluginState.Failed("x", 0, 1000, 6000)
    val (s, actions) = PluginLife.step(f, PluginEvent.RetryDue, 6000, policy)
    assertEquals(s, PluginState.Failed("x", 1, 1000, 6000 + policy.backoffMs))
    assertEquals(actions, List(PluginAction.Recycle, PluginAction.Retry))

  test("3 attempts / 60s, then Dead (design §4)"):
    var state: PluginState = PluginState.Running(0)
    var now = 0L
    val (s1, _) = PluginLife.step(state, PluginEvent.Trapped("e"), now, policy) // 1st failure, attempts=0
    state = s1
    // Three retries are allowed...
    for _ <- 1 to 3 do
      now = state.asInstanceOf[PluginState.Failed].retryAtMs
      val (s, actions) = PluginLife.step(state, PluginEvent.RetryDue, now, policy)
      assert(actions.contains(PluginAction.Retry), s"expected Retry, got $actions at $state")
      val (s2, _) = PluginLife.step(s, PluginEvent.Trapped("e"), now, policy) // the retry fails again
      state = s2
    // ...the fourth is refused: Dead instead of a 4th Retry.
    now = state.asInstanceOf[PluginState.Failed].retryAtMs
    val (finalState, finalActions) = PluginLife.step(state, PluginEvent.RetryDue, now, policy)
    assertEquals(finalState, PluginState.Dead("e"))
    assert(hasPlaceholder(finalActions))
    assert(!finalActions.contains(PluginAction.Retry))

  test("Dead is terminal: every event is a no-op"):
    val dead = PluginState.Dead("gone")
    for ev <- List(PluginEvent.Rendered, PluginEvent.Trapped("x"), PluginEvent.Deadline, PluginEvent.RetryDue) do
      assertEquals(PluginLife.step(dead, ev, 123, policy), (dead, Nil))

  test("a successful render after a retry returns to Running"):
    val f = PluginState.Failed("x", 1, 1000, 6000)
    assertEquals(PluginLife.step(f, PluginEvent.Rendered, 7000, policy), (PluginState.Running(1), Nil))

  test("the attempt window resets after windowMs since the episode's first failure"):
    val f = PluginState.Failed("x", 3, 0, 1000) // already exhausted, but the window has elapsed
    val (s, actions) = PluginLife.step(f, PluginEvent.RetryDue, 70000, policy) // 70000 - 0 > windowMs (60000)
    assertEquals(s, PluginState.Failed("x", 1, 70000, 70000 + policy.backoffMs))
    assertEquals(actions, List(PluginAction.Recycle, PluginAction.Retry))

  // ── Properties ───────────────────────────────────────────────────────

  private val genEvent: Gen[PluginEvent] = Gen.oneOf(
    Gen.const(PluginEvent.Rendered),
    Gen.alphaStr.map(PluginEvent.Trapped(_)),
    Gen.const(PluginEvent.Deadline),
    Gen.alphaStr.map(PluginEvent.InitErr(_)),
    Gen.alphaStr.map(PluginEvent.DecodeErr(_)),
    Gen.const(PluginEvent.RetryDue)
  )

  private def isFailureEvent(ev: PluginEvent): Boolean = ev match
    case PluginEvent.Trapped(_) | PluginEvent.Deadline | PluginEvent.InitErr(_) | PluginEvent.DecodeErr(_) => true
    case _ => false

  property("every Failed/Dead state entered by a failure event or an exhausted retry carries ShowPlaceholder"):
    forAll(genEvent, Gen.choose(0L, 100000L)): (ev, now) =>
      val starts = List(PluginState.Running(0), PluginState.Failed("prev", 0, 0, 0), PluginState.Dead("prev"))
      starts.forall { start =>
        val (next, actions) = PluginLife.step(start, ev, now, policy)
        val enteredFailure = isFailureEvent(ev) && !start.isInstanceOf[PluginState.Dead] // Dead ignores every event
        val enteredDead = next.isInstanceOf[PluginState.Dead] && !start.isInstanceOf[PluginState.Dead]
        !(enteredFailure || enteredDead) || hasPlaceholder(actions)
      }

  property("never more than maxAttempts Retry actions in one continuous failure episode"):
    forAll(Gen.choose(1, 3), Gen.choose(1L, 4000L)): (maxAttempts, backoff) =>
      val p = policy.copy(maxAttempts = maxAttempts, backoffMs = backoff, windowMs = 1000000L)
      var state: PluginState = PluginState.Running(0)
      var now = 0L
      val (afterFirst, _) = PluginLife.step(state, PluginEvent.Trapped("e"), now, p)
      state = afterFirst
      var retries = 0
      var rounds = 0
      while rounds < maxAttempts + 2 && state.isInstanceOf[PluginState.Failed] do
        val due = state.asInstanceOf[PluginState.Failed].retryAtMs
        now = due
        val (s, actions) = PluginLife.step(state, PluginEvent.RetryDue, now, p)
        if actions.contains(PluginAction.Retry) then
          retries += 1
          val (s2, _) = PluginLife.step(s, PluginEvent.Trapped("e"), now, p)
          state = s2
        else
          state = s
        rounds += 1
      retries <= maxAttempts && state.isInstanceOf[PluginState.Dead]
