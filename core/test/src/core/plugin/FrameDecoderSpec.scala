package core.plugin

import java.nio.charset.StandardCharsets.UTF_8

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.geometry.Size
import core.widget.{Draw, Style}

class FrameDecoderSpec extends ScalaCheckSuite:

  import FrameDecoder.{Decoded, MaxDraws, MaxTextByte}

  private def rectCmd(x: Int, y: Int, w: Long, h: Long, slot: String): WitVal =
    WitVal.Variant("rect", Some(WitVal.Record(Vector(
      "x" -> WitVal.S32(x), "y" -> WitVal.S32(y), "w" -> WitVal.U32(w), "h" -> WitVal.U32(h), "slot" -> WitVal.Enum(slot)
    ))))

  private def textCmd(x: Int, y: Int, text: Array[Byte], slot: String): WitVal =
    WitVal.Variant("text", Some(WitVal.Record(Vector(
      "x" -> WitVal.S32(x), "y" -> WitVal.S32(y), "text" -> WitVal.Str(text), "slot" -> WitVal.Enum(slot)
    ))))

  private def frame(w: Long, h: Long, draws: Vector[WitVal], declaredLen: Long = -1): WitVal =
    WitVal.Record(Vector(
      "size" -> WitVal.Record(Vector("w" -> WitVal.U32(w), "h" -> WitVal.U32(h))),
      "draws" -> WitVal.ListOf(draws, if declaredLen < 0 then draws.length.toLong else declaredLen)
    ))

  // ── Examples ─────────────────────────────────────────────────────────

  test("Clock frame: rect 0,0 W×H bg + text 8,0 \"tick 1\" fg"):
    val (w, h) = (64, 32)
    val v = frame(w, h, Vector(
      rectCmd(0, 0, w, h, "bg"),
      textCmd(8, 0, "tick 1".getBytes(UTF_8), "fg")
    ))
    val d = FrameDecoder.decode(v, Size(w, h))
    assertEquals(d.warnings, Nil)
    assertEquals(d.size, Size(w, h))
    assertEquals(d.draws, Vector(
      Draw.Rect(0, 0, w, h, SlotTheme.Default(Slot.Bg)),
      Draw.Text(8, 0, "tick 1", Style(SlotTheme.Default(Slot.Fg)))
    ))

  test("257 draws: first 256 kept, one warning naming the real count"):
    val draws = Vector.fill(257)(rectCmd(0, 0, 1, 1, "fg"))
    val v = frame(100, 100, draws)
    val d = FrameDecoder.decode(v, Size(100, 100))
    assertEquals(d.draws.length, MaxDraws)
    assertEquals(d.warnings, List(s"frame: 257 draws, truncated to $MaxDraws"))

  test("declaredLen beyond the C reader's 257-item cap still names the real count"):
    val draws = Vector.fill(257)(rectCmd(0, 0, 1, 1, "fg")) // the cap the C reader stops at
    val v = frame(100, 100, draws, declaredLen = 9000)
    val d = FrameDecoder.decode(v, Size(100, 100))
    assertEquals(d.draws.length, MaxDraws)
    assertEquals(d.warnings, List(s"frame: 9000 draws, truncated to $MaxDraws"))

  test("text over 1024 UTF-8 bytes: cut at the last code-point boundary, one warning per text"):
    val prefix = Array.fill(1023)('a'.toByte)
    val codepoint = "é".getBytes(UTF_8) // 2 bytes; the cut must not split it
    val bytes = prefix ++ codepoint // 1025 bytes total
    val v = frame(2000, 10, Vector(textCmd(0, 0, bytes, "fg")))
    val d = FrameDecoder.decode(v, Size(2000, 10))
    val text = d.draws.collect { case t: Draw.Text => t.s }.head
    assertEquals(text, "a" * 1023)
    assert(text.getBytes(UTF_8).length <= MaxTextByte)
    assertEquals(d.warnings, List(s"draws[0].text-cmd.text: truncated to $MaxTextByte bytes"))

  test("invalid UTF-8: U+FFFD replacement, never a throw, no warning required"):
    val bytes = Array(0x61.toByte, 0x80.toByte, 0x62.toByte) // 'a', lone continuation byte, 'b'
    val v = frame(100, 10, Vector(textCmd(0, 0, bytes, "fg")))
    val d = FrameDecoder.decode(v, Size(100, 10))
    val text = d.draws.collect { case t: Draw.Text => t.s }.head
    assertEquals(text, "a�b")

  test("frame.size larger than max on either axis: clamped, one warning"):
    val v = frame(200, 50, Vector.empty)
    val d = FrameDecoder.decode(v, Size(100, 100))
    assertEquals(d.size, Size(100, 50))
    assertEquals(d.warnings, List("frame.size: 200x50 larger than max 100x100, clamped"))

  test("rect not contained in [0, size): clipped to the frame and re-slotted error"):
    val v = frame(50, 50, Vector(rectCmd(40, 40, 30, 30, "accent")))
    val d = FrameDecoder.decode(v, Size(50, 50))
    assertEquals(d.draws, Vector(Draw.Rect(40, 40, 10, 10, SlotTheme.Default(Slot.Error))))
    assertEquals(d.warnings, Nil)

  test("rect with zero area after clipping is dropped"):
    val v = frame(50, 50, Vector(rectCmd(60, 60, 10, 10, "accent")))
    val d = FrameDecoder.decode(v, Size(50, 50))
    assertEquals(d.draws, Vector.empty)
    assertEquals(d.warnings, Nil)

  test("rect fully inside the frame keeps its own slot, unchanged"):
    val v = frame(50, 50, Vector(rectCmd(5, 5, 10, 10, "warn")))
    val d = FrameDecoder.decode(v, Size(50, 50))
    assertEquals(d.draws, Vector(Draw.Rect(5, 5, 10, 10, SlotTheme.Default(Slot.Warn))))

  test("shape mismatch: unknown slot name names the path draws[3].text-cmd.slot"):
    val draws = Vector(
      rectCmd(0, 0, 1, 1, "fg"),
      rectCmd(0, 0, 1, 1, "fg"),
      rectCmd(0, 0, 1, 1, "fg"),
      textCmd(0, 0, "x".getBytes(UTF_8), "nope")
    )
    val v = frame(10, 10, draws)
    val d = FrameDecoder.decode(v, Size(10, 10))
    assertEquals(d.warnings, List("draws[3].text-cmd.slot"))
    assertEquals(d.draws(3), Draw.Rect(0, 0, 10, 10, SlotTheme.Default(Slot.Error)))

  test("shape mismatch: missing field becomes an error rect, one warning naming it"):
    val badRect = WitVal.Variant("rect", Some(WitVal.Record(Vector(
      "x" -> WitVal.S32(0), "y" -> WitVal.S32(0), "slot" -> WitVal.Enum("fg")
    )))) // w, h missing
    val v = frame(10, 10, Vector(badRect))
    val d = FrameDecoder.decode(v, Size(10, 10))
    assertEquals(d.draws, Vector(Draw.Rect(0, 0, 10, 10, SlotTheme.Default(Slot.Error))))
    assert(d.warnings.head.startsWith("draws[0].rect-cmd."), d.warnings)

  test("shape mismatch: unknown variant case becomes an error rect, one warning"):
    val v = frame(10, 10, Vector(WitVal.Variant("glyph", None)))
    val d = FrameDecoder.decode(v, Size(10, 10))
    assertEquals(d.draws, Vector(Draw.Rect(0, 0, 10, 10, SlotTheme.Default(Slot.Error))))
    assertEquals(d.warnings, List("draws[0].draw"))

  test("non-record top level: empty, one warning"):
    assertEquals(FrameDecoder.decode(WitVal.Bool(true), Size(10, 10)),
      Decoded(Size(0, 0), Vector.empty, List("frame: not a record")))

  test("missing draws field: empty draws, one warning"):
    val v = WitVal.Record(Vector("size" -> WitVal.Record(Vector("w" -> WitVal.U32(10), "h" -> WitVal.U32(10)))))
    val d = FrameDecoder.decode(v, Size(10, 10))
    assertEquals(d.draws, Vector.empty)
    assertEquals(d.warnings, List("frame.draws: missing field"))

  // ── Properties: totality and bounds on arbitrary (including malformed) trees ──

  private def genWitVal(depth: Int): Gen[WitVal] =
    val leaf = Gen.oneOf(
      Gen.const(WitVal.Bool(true)),
      Gen.choose(0L, 500L).map(WitVal.U32(_)),
      Gen.choose(-500, 500).map(WitVal.S32(_)),
      Gen.choose(0L, 500L).map(WitVal.U64(_)),
      Gen.choose(0, 40).map(n => WitVal.Str(Array.fill(n)('a'.toByte))),
      Gen.oneOf("fg", "dim", "accent", "warn", "error", "bg", "bogus").map(WitVal.Enum(_)),
      Gen.choose(0, 10).map(WitVal.Other(_))
    )
    if depth <= 0 then leaf
    else Gen.frequency(
      3 -> leaf,
      2 -> (for
        n     <- Gen.choose(0, 3)
        names <- Gen.listOfN(n, Gen.oneOf("x", "y", "w", "h", "slot", "size", "draws", "text", "bogus"))
        vals  <- Gen.listOfN(n, genWitVal(depth - 1))
      yield WitVal.Record(names.zip(vals).toVector)),
      2 -> (for
        name    <- Gen.oneOf("rect", "text", "bogus")
        payload <- Gen.option(genWitVal(depth - 1))
      yield WitVal.Variant(name, payload)),
      2 -> (for
        n           <- Gen.choose(0, 260)
        items       <- Gen.listOfN(math.min(n, 10), genWitVal(depth - 1)) // bounded for generator speed
        declaredLen <- Gen.const(n.toLong)
      yield WitVal.ListOf(items.toVector, declaredLen))
    )

  private val genSize: Gen[Size] = for w <- Gen.choose(0, 100); h <- Gen.choose(0, 100) yield Size(w, h)

  property("decode is total and bounded on arbitrary WitVal trees, including malformed shapes"):
    forAll(genWitVal(3), genSize): (v, max) =>
      val d = FrameDecoder.decode(v, max)
      d.draws.length <= MaxDraws &&
      d.draws.forall {
        case t: Draw.Text => t.s.getBytes(UTF_8).length <= MaxTextByte
        case r: Draw.Rect => r.x >= 0 && r.y >= 0 && r.x + r.w <= d.size.w && r.y + r.h <= d.size.h
        case _            => true
      } &&
      d.size.w <= max.w && d.size.h <= max.h

  // ── Property: exact round trip for in-bounds frames ─────────────────

  private val genSlot: Gen[Slot] = Gen.oneOf(Slot.values.toSeq)

  private final case class TRect(x: Int, y: Int, w: Int, h: Int, slot: Slot)
  private final case class TText(x: Int, y: Int, text: String, slot: Slot)
  private final case class TFrame(size: Size, draws: Vector[Either[TRect, TText]])

  /** Only sampled when `size.w > 0 && size.h > 0`; the bounds still must not throw when it isn't. */
  private def genInBoundsRect(size: Size): Gen[TRect] =
    for
      w    <- Gen.choose(1, math.max(1, size.w))
      h    <- Gen.choose(1, math.max(1, size.h))
      x    <- Gen.choose(0, math.max(0, size.w - w))
      y    <- Gen.choose(0, math.max(0, size.h - h))
      slot <- genSlot
    yield TRect(x, y, w, h, slot)

  private def genInBoundsText(size: Size): Gen[TText] =
    for
      x    <- Gen.choose(0, size.w)
      y    <- Gen.choose(0, size.h)
      n    <- Gen.choose(0, 20)
      text <- Gen.listOfN(n, Gen.oneOf(('a' to 'z') :+ 'é' :+ '€')).map(_.mkString)
      slot <- genSlot
    yield TText(x, y, text, slot)

  private def genInBoundsFrame(max: Size): Gen[TFrame] =
    for
      w  <- Gen.choose(0, max.w)
      h  <- Gen.choose(0, max.h)
      n  <- if w > 0 && h > 0 then Gen.choose(0, 5) else Gen.const(0)
      ds <- Gen.listOfN(n, Gen.oneOf(genInBoundsRect(Size(w, h)).map(Left(_)), genInBoundsText(Size(w, h)).map(Right(_))))
    yield TFrame(Size(w, h), ds.toVector)

  private def encode(f: TFrame): WitVal = frame(f.size.w, f.size.h, f.draws.map {
    case Left(r)  => rectCmd(r.x, r.y, r.w, r.h, Slot.name(r.slot))
    case Right(t) => textCmd(t.x, t.y, t.text.getBytes(UTF_8), Slot.name(t.slot))
  })

  private def expectedDraws(f: TFrame): Vector[Draw] = f.draws.map {
    case Left(r)  => Draw.Rect(r.x, r.y, r.w, r.h, SlotTheme.Default(r.slot))
    case Right(t) => Draw.Text(t.x, t.y, t.text, Style(SlotTheme.Default(t.slot)))
  }

  private val genMaxAndFrame: Gen[(Size, TFrame)] =
    for
      max   <- genSize
      frame <- genInBoundsFrame(max)
    yield (max, frame)

  property("decode(encode(f)) == (f's draws, no warnings) for every in-bounds frame"):
    forAll(genMaxAndFrame): (max, f) =>
      FrameDecoder.decode(encode(f), max) == Decoded(f.size, expectedDraws(f), Nil)
