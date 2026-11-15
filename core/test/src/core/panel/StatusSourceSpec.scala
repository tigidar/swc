package core.panel

import java.nio.charset.StandardCharsets

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.geometry.Size
import swc.ipc.{Capability, Envelope, Err, IpcCodec, OutputStatusInfo, StatusResponse}
import core.widget.Draw

class StatusSourceSpec extends ScalaCheckSuite:

  private def out(name: String, focused: Boolean, active: Int, occupied: List[Int], title: Option[String] = None) =
    OutputStatusInfo(name, focused, active, occupied, title, "tile")

  private val dp1  = out("DP-1", focused = false, 2, List(1, 2))
  private val hdmi = out("HDMI-A-1", focused = true, 5, List(3), Some("foot"))
  private val two  = StatusResponse(List(dp1, hdmi))

  private def bytes(s: String) = s.getBytes(StandardCharsets.UTF_8)

  // ── NoStatusSource ──────────────────────────────────────────────────

  test("NoStatusSource: empty status, subscribe never calls back"):
    var calls = 0
    val sub = NoStatusSource.subscribe(_ => calls += 1)
    sub.cancel()
    assertEquals(NoStatusSource.current, SessionStatus.Empty)
    assertEquals(calls, 0)

  test("NoStatusSource: no session, so the panel draws exactly the gear, sensor + clock slots"):
    val st = PanelState("12:30", "55°C", "62%", "87%+", OutputSelector.select(NoStatusSource.current, OutputSelector.Focused))
    assertEquals(PanelView.slots(st).length, 5)

  // ── OutputSelector ──────────────────────────────────────────────────

  test("select Focused: the focused output, not the first"):
    assertEquals(OutputSelector.select(two, OutputSelector.Focused), Some(hdmi))

  test("select Focused: no focused output falls back to the first"):
    val none = StatusResponse(List(dp1, hdmi.copy(focused = false)))
    assertEquals(OutputSelector.select(none, OutputSelector.Focused), Some(dp1))

  test("select: no outputs is None"):
    assertEquals(OutputSelector.select(SessionStatus.Empty, OutputSelector.Focused), None)
    assertEquals(OutputSelector.select(SessionStatus.Empty, OutputSelector.Named("DP-1")), None)

  test("select Named: that output, even when unfocused; absent falls back to focused"):
    assertEquals(OutputSelector.select(two, OutputSelector.Named("DP-1")), Some(dp1))
    assertEquals(OutputSelector.select(two, OutputSelector.Named("DP-9")), Some(hdmi))

  // ── StatusFeed ──────────────────────────────────────────────────────

  private def env(r: swc.ipc.IpcResponse) = IpcCodec.encodeEnvelope(Envelope(Capability.Observe, r))
  private def ok(s: StatusResponse): StatusFrame = StatusFrame.Status(s, Capability.Observe)

  test("feed: one enveloped frame per line classifies to the same status"):
    val (f, got) = StatusFeed().feed(bytes(env(two) + "\n"))
    assertEquals(got, Vector(ok(two)))
    assertEquals(f.pending, Vector.empty)

  test("feed: a partial line waits for its newline"):
    val line = bytes(env(two) + "\n")
    val (f1, got1) = StatusFeed().feed(line.take(10))
    assertEquals(got1, Vector.empty)
    val (_, got2) = f1.feed(line.drop(10))
    assertEquals(got2, Vector(ok(two)))

  property("feed: any chunking of N frames yields the same N statuses, in order"):
    val frames = Vector(two, StatusResponse(List(dp1)), SessionStatus.Empty,
      StatusResponse(List(hdmi.copy(focusedWindowTitle = Some("æøå — ünïcode ✓")))))
    val all = frames.flatMap(s => bytes(env(s) + "\n"))
    forAll(Gen.listOf(Gen.choose(1, 40))) { sizes =>
      val cuts = sizes.scanLeft(0)(_ + _).filter(_ < all.length).distinct :+ all.length
      val chunks = cuts.zip(cuts.tail).map((a, b) => all.slice(a, b).toArray)
      val (_, got) = chunks.foldLeft((StatusFeed(), Vector.empty[StatusFrame])) {
        case ((f, acc), c) => val (g, o) = f.feed(c); (g, acc ++ o)
      }
      assertEquals(got, frames.map(ok))
    }

  test("feed: an err reply and garbage are Fatal, the next good frame still classifies"):
    val chunk = env(Err("boom")) + "\nnot json\n" + env(two) + "\n"
    val (_, got) = StatusFeed().feed(bytes(chunk))
    assertEquals(got.length, 3)
    assert(got(0).isInstanceOf[StatusFrame.Fatal] && got(1).isInstanceOf[StatusFrame.Fatal])
    assertEquals(got(2), ok(two))

  test("feed: blank lines are skipped"):
    val (_, got) = StatusFeed().feed(bytes("\n\n"))
    assertEquals(got, Vector.empty)

  test("feed: a runaway line is dropped once, not buffered forever"):
    val (f, got) = StatusFeed().feed(Array.fill(StatusFeed.MaxLine + 1)('x'.toByte))
    assertEquals(got.length, 1)
    assert(got.head.isInstanceOf[StatusFrame.Fatal])
    assertEquals(f.pending, Vector.empty)

  // ── Workspaces ──────────────────────────────────────────────────────

  test("cells: occupied ∪ active, ascending, only the active one flagged"):
    assertEquals(Workspaces.cells(out("X", true, 4, List(7, 1, 4))), Vector((1, false), (4, true), (7, false)))

  test("cells: an empty active workspace still shows"):
    assertEquals(Workspaces.cells(out("X", true, 3, Nil)), Vector((3, true)))

  test("compact: active bracketed, others padded to the same width"):
    assertEquals(Workspaces.compact(out("X", true, 3, List(1, 3, 5))), " 1 [3] 5 ")

  property("compact: every cell is 3 columns, exactly one is active"):
    forAll(Gen.choose(1, 9), Gen.listOf(Gen.choose(1, 9))) { (active, occ) =>
      val o = out("X", true, active, occ)
      val c = Workspaces.compact(o)
      assertEquals(c.length, 3 * Workspaces.cells(o).length)
      assertEquals(c.count(_ == '['), 1)
      assert(c.contains(s"[$active]"))
    }

  test("title: None and blank are empty; a long one is cut to TitleMax with ..."):
    assertEquals(Workspaces.title(out("X", true, 1, Nil)), "")
    assertEquals(Workspaces.title(out("X", true, 1, Nil, Some("   "))), "")
    assertEquals(Workspaces.title(out("X", true, 1, Nil, Some("foot"))), "foot")
    val long = Workspaces.title(out("X", true, 1, Nil, Some("a" * 200)))
    assertEquals(long.length, Workspaces.TitleMax)
    assert(long.endsWith("..."))

  test("widget: one text run per workspace, laid end to end, width = compact's"):
    val o = out("X", true, 2, List(1, 2, 9))
    val (size, draws) = Workspaces.widget(o)
    assertEquals(size, Clock.Font.textSize(Workspaces.compact(o)))
    val xs = draws.collect { case Draw.Text(x, _, s, _) => (x, s) }
    assertEquals(xs, Vector((0, " 1 "), (48, "[2]"), (96, " 9 ")))

  // ── PanelView with a session ────────────────────────────────────────

  test("PanelView: a session adds the workspace slot at the start and the title centred"):
    val buf = Size(1920, 32)
    val st  = PanelState("12:30", session = Some(hdmi))
    val placed = PanelView.place(Edge.Top, buf, st)
    assertEquals(PanelView.slots(st).length, 4)
    val texts = placed.flatMap(_.draws).collect { case Draw.Text(x, _, s, _) => (s, x) }.toMap
    assertEquals(texts("[5]"), 32 + 48)  // the gear, " 3 ", then "[5]"
    val titleX = texts("foot")
    assertEquals(titleX, (1920 - 4 * 16) / 2)

  test("PanelView: a session with no focused window omits the title slot"):
    assertEquals(PanelView.slots(PanelState("12:30", session = Some(dp1))).length, 3)
