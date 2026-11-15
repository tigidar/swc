package core.plugin

import munit.FunSuite

class PluginRunSpec extends FunSuite:

  private val spec = PluginSpec("spin", "/x/spin.wasm", recycleAfter = 3)

  test("the third render recycles and logs the count"):
    val (s1, e1) = PluginRun.step(spec, PluginState.Running(0), PluginEvent.Rendered, 0)
    val (s2, e2) = PluginRun.step(spec, s1, PluginEvent.Rendered, 0)
    val (s3, e3) = PluginRun.step(spec, s2, PluginEvent.Rendered, 0)
    assertEquals(List(e1, e2), List(Nil, Nil))
    assertEquals(e3, List(PluginEffect.Log("recycled after 3 renders"), PluginEffect.Restart))
    assertEquals(s3, PluginState.Running(0))

  test("a deadline shows the placeholder and logs failed: deadline exceeded"):
    val (s, e) = PluginRun.step(spec, PluginState.Running(0), PluginEvent.Deadline, 1000)
    assert(s.isInstanceOf[PluginState.Failed])
    assertEquals(e, List(PluginEffect.Placeholder, PluginEffect.Log("failed: deadline exceeded")))
    assertEquals(PluginRun.retryAt(s), Some(1000L + PluginRun.policy(spec).backoffMs))

  test("a due retry restarts then renders; three failed retries end Dead with one dead: line"):
    var s: PluginState = PluginRun.step(spec, PluginState.Running(0), PluginEvent.Deadline, 0)._1
    var now = 0L
    val logs = List.newBuilder[String]
    for _ <- 1 to 3 do
      now = PluginRun.retryAt(s).get
      val (r, e) = PluginRun.step(spec, s, PluginEvent.RetryDue, now)
      assertEquals(e, List(PluginEffect.Restart, PluginEffect.Render))
      val (f, e2) = PluginRun.step(spec, r, PluginEvent.Deadline, now)
      e2.foreach { case PluginEffect.Log(l) => logs += l; case _ => () }
      s = f
    val (dead, e3) = PluginRun.step(spec, s, PluginEvent.RetryDue, PluginRun.retryAt(s).get)
    assertEquals(dead, PluginState.Dead("deadline exceeded"))
    assertEquals(e3, List(PluginEffect.Placeholder, PluginEffect.Log("dead: deadline exceeded")))
    assertEquals(logs.result(), List.fill(3)("failed: deadline exceeded"))
    assertEquals(PluginRun.step(spec, dead, PluginEvent.RetryDue, Long.MaxValue), (dead, Nil))

  test("policy carries the spec's recycle_after"):
    assertEquals(PluginRun.policy(spec.copy(recycleAfter = 0)).recycleAfter, 0)
