package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.geometry.{Point, Rect, Size}
import swc.ipc.OutputStatusInfo
import core.widget.Draw

/** Click targets, pure hit-testing, hover damage, the pointer state machine, the detail popup. */
class PanelPointerSpec extends ScalaCheckSuite:

  /** Wide enough that no generated slot group crowds into another. */
  private val Wide = Size(4000, 32)

  private def out(active: Int, occupied: List[Int], title: Option[String] = None) =
    OutputStatusInfo("HEADLESS-1", focused = true, active, occupied, title, "tile")

  private val sensorText: Gen[String] = Gen.oneOf("", "55°C", "62%", "no reading", "eth0 1.2M")

  private val session: Gen[Option[OutputStatusInfo]] = Gen.option(for
    active   <- Gen.choose(1, 9)
    occupied <- Gen.listOf(Gen.choose(1, 9)).map(_.distinct)
    title    <- Gen.option(Gen.oneOf("foot", "a much longer window title"))
  yield out(active, occupied, title))

  private val state: Gen[PanelState] = for
    s     <- session
    texts <- Gen.listOfN(6, sensorText)
  yield PanelState("12:30", texts(0), texts(1), texts(2), s, texts(3), texts(4), texts(5))

  private def centre(r: Rect): Point = Point(r.x + r.w / 2, r.y + r.h / 2)

  private def panelAt(p: Point) = PointerState(Some(PointerSurface.Panel), p)

  private val press = PointerEvent.Button(PanelPointer.BtnLeft, pressed = true)

  // ── Targets and hit-testing ─────────────────────────────────────────

  test("the gear, one workspace target per cell, then title, sensors and clock in slot order") {
    val st = PanelState("12:30", thermal = "55°C", session = Some(out(2, List(1, 2), Some("foot"))))
    val ts = PanelView.targets(Edge.Top, Size(1920, 32), st)
    assertEquals(ts.map(_._1), Vector(PanelTarget.Gear, PanelTarget.Workspace(1), PanelTarget.Workspace(2), PanelTarget.Title,
      PanelTarget.Thermal, PanelTarget.Clock))
    assertEquals(ts.slice(1, 3).map(_._2), Vector(Rect(32, 0, 48, 32), Rect(80, 0, 48, 32)))
  }

  property("hit-testing is total and returns exactly the target whose rectangle holds the point") {
    forAll(state, Gen.choose(-20, 4020), Gen.choose(-5, 40)) { (st, x, y) =>
      val ts  = PanelView.targets(Edge.Top, Wide, st)
      val p   = Point(x, y)
      val all = ts.filter(_._2.contains(p)).map(_._1)
      all.length <= 1 && PanelView.hit(ts, p) == all.headOption
    }
  }

  property("every workspace on the indicator is a target, and its cell's centre hits it") {
    forAll(state) { st =>
      val ts    = PanelView.targets(Edge.Top, Wide, st)
      val cells = ts.collect { case (PanelTarget.Workspace(n), r) => (n, r) }
      val want  = st.session.toVector.flatMap(o => Workspaces.cells(o).map(_._1))
      cells.map(_._1) == want &&
        cells.forall((n, r) => PanelView.hit(ts, centre(r)).contains(PanelTarget.Workspace(n)))
    }
  }

  property("workspace cells tile the indicator: adjacent, together as wide as its widget") {
    forAll(session.suchThat(_.nonEmpty).map(_.get)) { o =>
      val rs = Workspaces.cellRects(o).map(_._2)
      rs.zip(rs.drop(1)).forall((a, b) => a.x + a.w == b.x) &&
        rs.map(_.w).sum == Workspaces.widget(o)._1.w && rs.headOption.forall(_.x == 0)
    }
  }

  property("vertical panels: hit-testing stays total") {
    forAll(state, Gen.oneOf(Edge.Left, Edge.Right), Gen.choose(-5, 40), Gen.choose(-5, 1100)) { (st, e, x, y) =>
      val ts = PanelView.targets(e, Size(32, 1080), st)
      PanelView.hit(ts, Point(x, y)) == ts.find(_._2.contains(Point(x, y))).map(_._1)
    }
  }

  // ── Hover ───────────────────────────────────────────────────────────

  property("a hover change repaints only inside hoverDamage, and nothing when it does not change") {
    forAll(state, Gen.choose(0, 12), Gen.choose(0, 12)) { (st, i, j) =>
      val ts       = PanelView.targets(Edge.Top, Wide, st)
      val pick     = (k: Int) => ts.lift(k).map(_._1) // past the end = no hover
      val (h1, h2) = (pick(i), pick(j))
      val d1       = PanelView.draws(Edge.Top, Wide, st, h1)
      val d2       = PanelView.draws(Edge.Top, Wide, st, h2)
      val changed  = d1.diff(d2) ++ d2.diff(d1)
      PanelView.hoverDamage(Edge.Top, Wide, st, h1, h2) match
        case None => changed.isEmpty
        case Some(dmg) =>
          h1 != h2 && changed.forall {
            case Draw.Rect(x, y, w, h, _) =>
              x >= dmg.x && y >= dmg.y && x + w <= dmg.x + dmg.w && y + h <= dmg.y + dmg.h
            case _ => false
          }
    }
  }

  test("the hover highlight is a HoverBg rect over the target, painted under the widgets") {
    val st = PanelState("12:30", thermal = "55°C")
    val ts = PanelView.targets(Edge.Top, Size(1920, 32), st)
    val r  = PanelView.rectOf(ts, PanelTarget.Thermal).get
    val ds = PanelView.draws(Edge.Top, Size(1920, 32), st, Some(PanelTarget.Thermal))
    assertEquals(ds(1), Draw.Rect(r.x, r.y, r.w, r.h, PanelView.HoverBg))
    assertEquals(PanelView.hoverDamage(Edge.Top, Size(1920, 32), st, None, Some(PanelTarget.Thermal)), Some(r))
  }

  // ── Pointer state machine ───────────────────────────────────────────

  test("enter, motion, leave: hover follows the pointer and clears on leave") {
    val st = PanelState("12:30", thermal = "55°C")
    val ts = PanelView.targets(Edge.Top, Size(1920, 32), st)
    val th = centre(PanelView.rectOf(ts, PanelTarget.Thermal).get)
    val s1 = PanelPointer.step(PointerState.Outside, PointerEvent.Enter(PointerSurface.Panel, 600, 1))
    assertEquals(PanelPointer.hover(s1, ts), None)
    val s2 = PanelPointer.step(s1, PointerEvent.Motion(th.x, th.y))
    assertEquals(PanelPointer.hover(s2, ts), Some(PanelTarget.Thermal))
    assertEquals(PanelPointer.step(s2, press), s2)
    assertEquals(PanelPointer.hover(PanelPointer.step(s2, PointerEvent.Leave), ts), None)
    val onPopup = PanelPointer.step(s2, PointerEvent.Enter(PointerSurface.Detail, th.x, th.y))
    assertEquals(PanelPointer.hover(onPopup, ts), None)
  }

  property("a left press on a workspace cell switches to that workspace") {
    forAll(state) { st =>
      val ts = PanelView.targets(Edge.Top, Wide, st)
      ts.collect { case (PanelTarget.Workspace(n), r) => (n, r) }.forall { (n, r) =>
        PanelPointer.click(panelAt(centre(r)), ts, press).contains(PanelAction.SwitchWorkspace(n))
      }
    }
  }

  property("only a left press clicks: releases and other buttons never act") {
    forAll(state, Gen.choose(0, 4000), Gen.choose(0, 31), Gen.choose(0x110, 0x117), Gen.oneOf(true, false)) {
      (st, x, y, button, pressed) =>
        val ts  = PanelView.targets(Edge.Top, Wide, st)
        val act = PanelPointer.click(panelAt(Point(x, y)), ts, PointerEvent.Button(button, pressed))
        (button == PanelPointer.BtnLeft && pressed) || act.isEmpty
    }
  }

  test("thermal toggles the detail view, the clock does nothing, the popup closes itself") {
    val st = PanelState("12:30", thermal = "55°C")
    val ts = PanelView.targets(Edge.Top, Size(1920, 32), st)
    val at = (t: PanelTarget) => panelAt(centre(PanelView.rectOf(ts, t).get))
    assertEquals(PanelPointer.click(at(PanelTarget.Thermal), ts, press), Some(PanelAction.ToggleDetail(PanelTarget.Thermal)))
    assertEquals(PanelPointer.click(at(PanelTarget.Clock), ts, press), None)
    assertEquals(PanelPointer.click(PointerState(Some(PointerSurface.Detail), Point(3, 3)), ts, press),
      Some(PanelAction.CloseDetail))
    assertEquals(PanelPointer.click(PointerState.Outside, ts, press), None)
  }

  // ── Detail popup ────────────────────────────────────────────────────

  test("R3: one line per thermal zone, Policy last; none says so") {
    val rs = List(
      ThermalReading("INT3400 Thermal", 20000, ThermalKind.Policy, ok = true),
      ThermalReading("x86_pkg_temp", 55000, ThermalKind.Cpu, ok = true),
      ThermalReading("TSKN", 0, ThermalKind.Skin, ok = false))
    assertEquals(DetailPopup.thermalLines(rs), List("x86_pkg_temp  55°C", "TSKN  no reading", "INT3400 Thermal  20°C"))
    assertEquals(DetailPopup.thermalLines(Nil), List("no thermal zones"))
  }

  property("popup size is N lines of glyph height plus padding, as wide as the longest line") {
    forAll(Gen.nonEmptyListOf(Gen.alphaStr)) { lines =>
      val sz = DetailPopup.size(lines)
      sz.h == lines.length * DetailPopup.Font.h + 2 * DetailPopup.Pad &&
        sz.w == math.max(1, lines.map(_.length).max) * DetailPopup.Font.w + 2 * DetailPopup.Pad &&
        DetailPopup.draws(lines).collect { case t: Draw.Text => t }.length == lines.length
    }
  }

  property("popup sits one panel thickness off the edge and, when it fits, inside the panel's length") {
    forAll(Gen.oneOf(Edge.values.toSeq), Gen.choose(0, 1900), Gen.choose(16, 600), Gen.choose(16, 400)) {
      (edge, start, pw, ph) =>
        val buf   = if edge.isHorizontal then Size(1920, 32) else Size(32, 1080)
        val slot  = if edge.isHorizontal then Rect(start, 0, 40, 32) else Rect(0, start % 1080, 32, 32)
        val pl    = DetailPopup.place(edge, buf, slot, Size(pw, ph))
        val (pos, extent, length) =
          if edge.isHorizontal then (pl.left, pw, buf.w) else (pl.top, ph, buf.h)
        val off = edge match
          case Edge.Top    => pl.top
          case Edge.Bottom => pl.bottom
          case Edge.Left   => pl.left
          case Edge.Right  => pl.right
        val thickness = if edge.isHorizontal then buf.h else buf.w
        off == thickness && pos >= 0 && (extent > length || pos + extent <= length) &&
          (pl.anchor & Panel.anchorMask(edge)) != 0
    }
  }

  test("target names round-trip; unknown names do not parse") {
    import PanelTarget.*
    val all = Vector(Workspace(3), Title, Cpu, Thermal, Memory, Disk, Battery, Net, Clock)
    assert(all.forall(t => PanelTarget.parse(PanelTarget.name(t)).contains(t)))
    assertEquals(PanelTarget.parse("workspace:x"), None)
    assertEquals(PanelTarget.parse("nope"), None)
  }
