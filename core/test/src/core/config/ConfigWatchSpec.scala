package core.config

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import ConfigWatch.*

/** The event filter and the coalescing rule of `swcmsg watch-config`. */
class ConfigWatchSpec extends ScalaCheckSuite:

  private val Ov = "/home/u/.config/swc/overrides.json"

  test("basename and parent of the overrides path") {
    assertEquals(basename(Ov), "overrides.json")
    assertEquals(parent(Ov), "/home/u/.config/swc")
    assertEquals(basename("overrides.json"), "overrides.json")
    assertEquals(parent("overrides.json"), ".")
    assertEquals(parent("/overrides.json"), "/")
  }

  test("relevant: the target's basename with IN_CLOSE_WRITE, IN_MOVED_TO or IN_DELETE") {
    assert(relevant("overrides.json", InCloseWrite, Ov))
    assert(relevant("overrides.json", InMovedTo, Ov))
    assert(relevant("overrides.json", InDelete, Ov))
  }

  test("relevant: false for another file in the directory") {
    assert(!relevant("overrides.json.tmp", InCloseWrite, Ov))
    assert(!relevant("other.json", InMovedTo, Ov))
    assert(!relevant("", InDelete, Ov))
  }

  test("relevant: false for open, modify, create, moved-from and attrib") {
    val IN_MODIFY = 0x2; val IN_ATTRIB = 0x4; val IN_OPEN = 0x20; val IN_MOVED_FROM = 0x40; val IN_CREATE = 0x100
    for m <- Seq(IN_MODIFY, IN_ATTRIB, IN_OPEN, IN_MOVED_FROM, IN_CREATE) do
      assert(!relevant("overrides.json", m, Ov), s"mask 0x${m.toHexString}")
  }

  test("watchLost on IN_IGNORED, IN_DELETE_SELF, IN_MOVE_SELF only") {
    assert(watchLost(InIgnored)); assert(watchLost(InDeleteSelf)); assert(watchLost(InMoveSelf))
    assert(!watchLost(InCloseWrite | InMovedTo | InDelete))
  }

  test("Debounce: nothing pending blocks, a pending event times out at its deadline") {
    val d = Debounce(250)
    assertEquals(d.timeoutMs(0), -1)
    assert(!d.due(1000))
    val e = d.onEvent(1000)
    assertEquals(e.timeoutMs(1100), 150)
    assert(!e.due(1249))
    assert(e.due(1250))
    assertEquals(e.fired.timeoutMs(2000), -1)
  }

  test("Debounce.reloads: a tmp+mv pair (close-write then moved-to) is one reload") {
    assertEquals(Debounce.reloads(Seq(1000L, 1002L), 250), Seq(1252L))
  }

  test("Debounce.reloads: two writes a second apart are two reloads") {
    assertEquals(Debounce.reloads(Seq(1000L, 2000L), 250), Seq(1250L, 2250L))
  }

  test("Debounce.reloads: no events, no reload") {
    assertEquals(Debounce.reloads(Seq.empty, 250), Seq.empty)
  }

  private val genBurst: Gen[(Long, List[Long], Long)] =
    for
      window <- Gen.choose(1L, 1000L)
      start  <- Gen.choose(0L, 1000000L)
      n      <- Gen.choose(1, 50)
      offs   <- Gen.listOfN(n, Gen.choose(0L, window - 1))
    yield (window, offs.map(start + _).sorted, start)

  property("N events inside one window → exactly one reload") {
    forAll(genBurst) { case (window, events, _) =>
      assertEquals(Debounce.reloads(events, window).size, 1)
    }
  }

  property("bursts separated by at least the window → one reload each, after each burst's last event") {
    val gen =
      for
        window <- Gen.choose(1L, 500L)
        k      <- Gen.choose(1, 8)
        sizes  <- Gen.listOfN(k, Gen.choose(1, 10))
        gaps   <- Gen.listOfN(k, Gen.choose(0L, 2000L))
      yield (window, sizes, gaps)
    forAll(gen) { case (window, sizes, gaps) =>
      // Burst i: `size` simultaneous events; the next burst starts ≥ window later.
      var t = 0L
      val bursts = sizes.zip(gaps).map { case (size, gap) =>
        val b = List.fill(size)(t)
        t += window + gap
        b
      }
      val fires = Debounce.reloads(bursts.flatten, window)
      assertEquals(fires, bursts.map(_.last + window))
    }
  }
