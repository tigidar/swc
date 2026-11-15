package core.windows

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.{Arbitrary, Gen}

import core.geometry.Rect
import core.state.{DecorationPref, WindowRule}
import core.widget.{Draw, Icons, Raster}
import pixfont.Blit.Clip

/** The server-side title bar — config, label, layout, hit test, clamps, coalescing. */
class DecorationSpec extends ScalaCheckSuite:

  import Decoration.*

  // ── config ──────────────────────────────────────────────────────────

  test("decorations: off by default, on|off parsed, anything else warns and stays off"):
    assertEquals(parse("{}"), (Mode.Off, Nil))
    assertEquals(parse("""{"decorations": null}"""), (Mode.Off, Nil))
    assertEquals(parse("""{"decorations": "on"}"""), (Mode.On, Nil))
    assertEquals(parse("""{"decorations": "off"}"""), (Mode.Off, Nil))
    val (m, w) = parse("""{"decorations": true}""")
    assertEquals(m, Mode.Off)
    assertEquals(w, List("config: decorations true is not off|on; ignored"))
    assertEquals(parse("""{"decorations": "ON"}""")._2.size, 1)
    assertEquals(parse("not json")._1, Mode.Off)
    assertEquals(parse("not json")._2.size, 1)
    assertEquals(parse("[]")._2, List("config: top level is not an object; ignored"))

  test("reload: off → on without the global creates it"):
    assertEquals(reload(Mode.Off, Mode.On, globalExists = false), Reload.CreateGlobal)
    val line = reloadLine(Reload.CreateGlobal)
    assert(line.exists(l => l.contains("decorations on") && l.contains("created")), line)

  test("reload: off → on with the global kept from an earlier on re-decides by rule"):
    assertEquals(reload(Mode.Off, Mode.On, globalExists = true), Reload.ReDecideByRule)
    assert(reloadLine(Reload.ReDecideByRule).exists(_.contains("re-decided by windowRules")))

  test("reload: on → off keeps the global and answers every decoration client_side"):
    assertEquals(reload(Mode.On, Mode.Off, globalExists = true), Reload.ReDecideClientSide)
    assertEquals(reload(Mode.On, Mode.Off, globalExists = false), Reload.ReDecideClientSide)
    val line = reloadLine(Reload.ReDecideClientSide)
    assert(line.exists(l => l.contains("decorations off") && l.contains("client_side") && l.contains("kept")), line)

  test("reload: the same mode does nothing and logs nothing"):
    for m <- List(Mode.Off, Mode.On); g <- List(true, false) do
      assertEquals(reload(m, m, g), Reload.Unchanged)
    assertEquals(reloadLine(Reload.Unchanged), None)

  test("reload: no line says restart required"):
    for r <- Reload.values do assert(!reloadLine(r).exists(_.contains("restart required")), r)

  test("reload: after on → off, modeFor answers client_side whatever the rules say"):
    val rules = List(WindowRule(appIdPattern = "^a$", decorations = Some(DecorationPref.Server)))
    assertEquals(modeFor("a", rules, Mode.Off), Wanted.ClientSide)
    assertEquals(modeFor("a", rules, Mode.On), Wanted.ServerSide)

  test("decorations is an overridable key (a user setting, not a grant)"):
    assert(core.config.ConfigOverrides.Overridable("decorations"))
    assert(!core.config.ConfigOverrides.SystemOnly("decorations"))

  // ── label ───────────────────────────────────────────────────────────

  test("control characters are removed from title and app id"):
    assertEquals(clean("a\u0000b\u001bc\u007fd\u0085e\u009ff\tg\nh"), "abcdefgh")

  test("a title past 64 cells ends in ..., 64 exactly is kept whole"):
    assertEquals(clean("x" * 64), "x" * 64)
    assertEquals(clean("x" * 65), "x" * 61 + "...")
    assertEquals(clean("x" * 10000).length, 64)

  test("control characters do not count towards the cap"):
    assertEquals(clean("\u0001" * 100 + "x" * 64), "x" * 64)

  test("a code point outside the BMP is one ? cell"):
    assertEquals(clean("a😀b"), "a?b")

  test("label joins title and [app id]"):
    assertEquals(label(Some("vim"), Some("foot")), "vim [foot]")
    assertEquals(label(None, Some("foot")), "[foot]")
    assertEquals(label(Some("vim"), None), "vim")
    assertEquals(label(Some("\u0001"), None), "")

  property("label: no control character survives, each part at most 64 cells"):
    forAll { (t: String, a: String) =>
      val l = label(Some(t), Some(a))
      l.forall(c => !Format_isControl(c)) && l.length <= 2 * MaxLabelCells + 3
    }

  private def Format_isControl(c: Char): Boolean = core.panel.Format.isControl(c.toInt)

  test("fit cuts to the columns with ..."):
    assertEquals(fit("abcdef", 10), "abcdef")
    assertEquals(fit("abcdef", 5), "ab...")
    assertEquals(fit("abcdef", 2), "..")
    assertEquals(fit("abcdef", 0), "")
    assertEquals(fit("abcdef", -5), "")

  // ── draws stay inside the bar ───────────────────────────────────────

  private def inside(d: Draw, w: Int): Boolean = d match
    case Draw.Rect(x, y, rw, rh, _) => x >= 0 && y >= 0 && rw >= 0 && rh >= 0 && x.toLong + rw <= w && y.toLong + rh <= BarHeight
    case Draw.Text(x, y, s, _)      => x >= 0 && y >= 0 && x.toLong + s.length.toLong * Font.w <= w && y.toLong + Font.h <= BarHeight
    case Draw.Glyphs(x, y, cs, _)   => x >= 0 && y >= 0 && x.toLong + cs.length.toLong * Font.w <= w && y.toLong + Font.h <= BarHeight

  private val anyInt: Gen[Int] = Gen.oneOf(Gen.choose(Int.MinValue, Int.MaxValue),
    Gen.oneOf(Int.MinValue, -1, 0, 1, 2, 33, 34, 35, MaxBarWidth, MaxBarWidth + 1, Int.MaxValue))

  property("no title and no width produce a draw outside the bar's rectangle"):
    forAll(Arbitrary.arbitrary[String], Arbitrary.arbitrary[String], anyInt) { (t, a, w) =>
      val bw = barWidth(w)
      draws(label(Some(t), Some(a)), w).forall(inside(_, bw))
    }

  test("the raster writes no pixel outside the bar for a long hostile title"):
    val w = 300
    val px = Array.fill(w * (BarHeight + 10))(0)
    Raster.ints(px, w, BarHeight + 10, Clip.of(w, BarHeight + 10), draws(label(Some("ÿ" * 500), Some("x" * 500)), w))
    assert(px.drop(w * BarHeight).forall(_ == 0))

  test("a wide bar draws the label, the border and the close cross"):
    val ds = draws("hello", 400)
    assert(ds.contains(Draw.Text(Border + TextPad, Border, "hello", core.widget.Style(TextColour))), ds)
    assert(ds.exists { case Draw.Rect(_, _, _, _, c) => c == CloseColour; case _ => false })
    assert(ds.contains(Draw.Rect(0, 0, 400, Border, BorderColour)))

  test("a bar too narrow for the close button draws neither button nor text past it"):
    assertEquals(closeRect(10), None)
    assert(draws("hello", 10).forall(inside(_, 10)))

  // ── geometry clamps ─────────────────────────────────────────────────

  property("barWidth is within [1, MaxBarWidth] for every Int"):
    forAll(anyInt) { w => val b = barWidth(w); b >= 1 && b <= MaxBarWidth }

  property("bufferBytes is w*h*4 in Long, never negative, never wrapped"):
    forAll(anyInt, anyInt) { (w, h) =>
      val b = bufferBytes(w, h)
      val exact = BigInt(math.max(0L, w.toLong)) * BigInt(math.max(0L, h.toLong)) * 4
      b >= 0 && BigInt(b) == exact.min(BigInt(Long.MaxValue))
    }

  property("a buffer is allowed only within the per-bar and total caps"):
    forAll(anyInt, anyInt, Gen.choose(0L, MaxTotalBytes * 2)) { (w, h, used) =>
      val ok = bufferAllowed(w, h, used)
      !ok || (w > 0 && h > 0 && bufferBytes(w, h) <= MaxBufferBytes && used + bufferBytes(w, h) <= MaxTotalBytes)
    }

  test("the widest bar fits the per-bar cap; one pixel wider would not"):
    assert(bufferAllowed(MaxBarWidth, BarHeight, 0L))
    assert(!bufferAllowed(MaxBarWidth + 1, BarHeight, 0L))
    assert(!bufferAllowed(Int.MaxValue, Int.MaxValue, 0L))
    assert(!bufferAllowed(100, BarHeight, MaxTotalBytes))

  property("inset never wraps, never goes below 1x1, and puts the client under the bar"):
    forAll(anyInt, anyInt, anyInt, anyInt) { (x, y, w, h) =>
      val r = inset(Rect(x, y, w, h))
      r.w >= 1 && r.h >= 1 && r.x == x &&
        r.y.toLong == math.min(Int.MaxValue.toLong, y.toLong + BarHeight)
    }

  test("inset and outer: a tile 1920x1080 at 0,0 gives the client 0,34 1920x1046"):
    assertEquals(inset(Rect(0, 0, 1920, 1080)), Rect(0, BarHeight, 1920, 1080 - BarHeight))
    assertEquals(outer(inset(Rect(0, 0, 1920, 1080))), Rect(0, 0, 1920, 1080))

  // ── hit test ────────────────────────────────────────────────────────

  test("hit test: close button at the right end, title elsewhere, nothing outside"):
    val w = 400
    val c = closeRect(w).get
    assertEquals(hitTest(c.x + 1.0, c.y + 1.0, w), Some(Part.Close))
    assertEquals(hitTest(c.x - 1.0, 5.0, w), Some(Part.Title))
    assertEquals(hitTest(5.0, 5.0, w), Some(Part.Title))
    assertEquals(hitTest(-1.0, 5.0, w), None)
    assertEquals(hitTest(5.0, BarHeight.toDouble, w), None)
    assertEquals(hitTest(w.toDouble, 5.0, w), None)
    assertEquals(hitTest(Double.NaN, 5.0, w), None)

  property("hit test is total and inside-only"):
    forAll(Gen.choose(-1e6, 1e6), Gen.choose(-1e6, 1e6), anyInt) { (x, y, w) =>
      hitTest(x, y, w) match
        case None    => x < 0 || y < 0 || x >= barWidth(w) || y >= BarHeight
        case Some(_) => x >= 0 && y >= 0 && x < barWidth(w) && y < BarHeight
    }

  // ── redraw coalescing ───────────────────────────────────────────────

  test("1000 title changes in one frame give one redraw"):
    val id = WindowId(7L)
    val p = (1 to 1000).foldLeft(Pending.empty)((p, _) => p.mark(id))
    val (ids, rest) = p.drain
    assertEquals(ids, Set(id))
    assert(rest.isEmpty)

  test("a destroyed window is forgotten"):
    val id = WindowId(7L)
    assert(Pending.empty.mark(id).forget(id).isEmpty)

  test("the close icon is symmetric both ways"):
    val rows = Icons.Close.rows.toVector
    assertEquals(rows, rows.reverse)
    assert(rows.forall(r => Integer.reverse(r) >>> 16 == r))

  // ── per-app mode ────────────────────────────────────────────────────

  private val csd = WindowRule("^csd-app$", decorations = Some(DecorationPref.Client))

  test("modeFor: no rule or no matching rule is server_side under on"):
    assertEquals(modeFor("foot", Nil, Mode.On), Wanted.ServerSide)
    assertEquals(modeFor("foot", List(csd), Mode.On), Wanted.ServerSide)
    assertEquals(modeFor("", List(csd), Mode.On), Wanted.ServerSide)

  test("modeFor: the anchored pattern matches exactly its app id"):
    assertEquals(modeFor("csd-app", List(csd), Mode.On), Wanted.ClientSide)
    assertEquals(modeFor("csd-app-2", List(csd), Mode.On), Wanted.ServerSide)
    assertEquals(modeFor("x-csd-app", List(csd), Mode.On), Wanted.ServerSide)

  test("modeFor: the first matching rule with a decorations field wins; rules without one are skipped"):
    val placeOnly = WindowRule("csd", workspace = Some(2))
    val server = WindowRule("csd", decorations = Some(DecorationPref.Server))
    assertEquals(modeFor("csd-app", List(placeOnly, csd, server), Mode.On), Wanted.ClientSide)
    assertEquals(modeFor("csd-app", List(placeOnly, server, csd), Mode.On), Wanted.ServerSide)
    assertEquals(modeFor("csd-app", List(placeOnly), Mode.On), Wanted.ServerSide)

  test("modeFor: off is client_side whatever the rules say"):
    val server = WindowRule(".*", decorations = Some(DecorationPref.Server))
    assertEquals(modeFor("foot", List(server), Mode.Off), Wanted.ClientSide)
    assertEquals(modeFor("csd-app", List(csd), Mode.Off), Wanted.ClientSide)

  property("modeFor: rules without a decorations field never change the answer"):
    forAll(Gen.alphaNumStr, Gen.listOf(Gen.alphaNumStr)) { (appId, patterns) =>
      val plain = patterns.map(p => WindowRule(p, floating = Some(true)))
      assertEquals(modeFor(appId, plain, Mode.On), Wanted.ServerSide)
      assertEquals(modeFor(appId, plain :+ csd, Mode.On), modeFor(appId, List(csd), Mode.On))
    }

  test("protocol mode values and the off-with-rules log line"):
    assertEquals(protocolMode(Wanted.ClientSide), 1)
    assertEquals(protocolMode(Wanted.ServerSide), 2)
    assertEquals(ignoredRulesLine(Mode.Off, List(csd, WindowRule("a"))),
      Some("[compositor] config: decorations off; 1 windowRules decorations field(s) ignored"))
    assertEquals(ignoredRulesLine(Mode.On, List(csd)), None)
    assertEquals(ignoredRulesLine(Mode.Off, List(WindowRule("a"))), None)
