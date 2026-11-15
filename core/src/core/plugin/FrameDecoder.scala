package core.plugin

import java.nio.charset.StandardCharsets
import scala.collection.mutable

import core.geometry.Size
import core.widget.{Draw, Style}

private type Warnings = mutable.Builder[String, List[String]]

/**
 * Decodes one WIT `frame` value (design
 * [[projects.internal.strut.designs.wasm-plugin-host]] §5) into the
 * [[core.widget.Draw]] list the ordinary raster path consumes. Total: every
 * malformed shape degrades to a visible error marker or a warning, never a
 * throw — a plugin cannot crash the host through its render output.
 *
 * WIT shape mirrored here (`strut:widget@0.1.0`'s `types` interface):
 * `frame { size: size, draws: list<draw> }`,
 * `draw = variant { rect(rect-cmd), text(text-cmd) }`,
 * `rect-cmd { x: s32, y: s32, w: u32, h: u32, slot }`,
 * `text-cmd { x: s32, y: s32, text: string, slot }`.
 */
object FrameDecoder:

  final case class Decoded(size: Size, draws: Vector[Draw], warnings: List[String])

  val MaxDraws    = 256
  val MaxTextByte = 1024

  def decode(v: WitVal, max: Size): Decoded =
    v match
      case WitVal.Record(fields) =>
        val warnings = List.newBuilder[String]
        val size = clampSize(readSize(fields, warnings), max, warnings)
        val rawItems = readDraws(fields, warnings)
        val draws = rawItems.zipWithIndex.flatMap { case (d, i) => decodeDraw(d, i, size, warnings) }
        Decoded(size, draws, warnings.result())
      case _ =>
        Decoded(Size(0, 0), Vector.empty, List("frame: not a record"))

  private def field(fields: Vector[(String, WitVal)], name: String): Option[WitVal] =
    fields.find(_._1 == name).map(_._2)

  private def readSize(fields: Vector[(String, WitVal)], warnings: Warnings): Size =
    field(fields, "size") match
      case Some(WitVal.Record(sf)) =>
        (field(sf, "w"), field(sf, "h")) match
          case (Some(WitVal.U32(w)), Some(WitVal.U32(h))) =>
            Size(clampNonNegativeInt(w), clampNonNegativeInt(h))
          case _ =>
            warnings += "frame.size: malformed"
            Size(0, 0)
      case _ =>
        warnings += "frame.size: malformed"
        Size(0, 0)

  private def clampNonNegativeInt(v: Long): Int =
    if v < 0 then 0 else if v > Int.MaxValue then Int.MaxValue else v.toInt

  private def clampSize(
    size: Size,
    max: Size,
    warnings: Warnings
  ): Size =
    if size.w <= max.w && size.h <= max.h then size
    else
      warnings += s"frame.size: ${size.w}x${size.h} larger than max ${max.w}x${max.h}, clamped"
      Size(math.min(size.w, max.w), math.min(size.h, max.h))

  private def readDraws(
    fields: Vector[(String, WitVal)],
    warnings: Warnings
  ): Vector[WitVal] =
    field(fields, "draws") match
      case Some(WitVal.ListOf(items, declaredLen)) =>
        val n = math.max(declaredLen, items.length.toLong)
        if n > MaxDraws then warnings += s"frame: $n draws, truncated to $MaxDraws"
        items.take(MaxDraws)
      case Some(_) =>
        warnings += "frame.draws: not a list"
        Vector.empty
      case None =>
        warnings += "frame.draws: missing field"
        Vector.empty

  private def decodeDraw(
    v: WitVal,
    i: Int,
    size: Size,
    warnings: Warnings
  ): Option[Draw] =
    def mismatch(path: String): Option[Draw] =
      warnings += s"draws[$i].$path"
      Some(Draw.Rect(0, 0, size.w, size.h, SlotTheme.Default(Slot.Error)))

    v match
      case WitVal.Variant("rect", Some(WitVal.Record(rf))) =>
        decodeRectCmd(rf) match
          case Left(badField)  => mismatch(s"rect-cmd.$badField")
          case Right(rawRect)  => clipRect(rawRect, size)
      case WitVal.Variant("text", Some(WitVal.Record(tf))) =>
        decodeTextCmd(tf) match
          case Left(badField) => mismatch(s"text-cmd.$badField")
          case Right((text, truncated)) =>
            if truncated then warnings += s"draws[$i].text-cmd.text: truncated to $MaxTextByte bytes"
            Some(text)
      case WitVal.Variant(_, _) => mismatch("draw")
      case _                    => mismatch("draw")

  private final case class RawRect(x: Int, y: Int, w: Long, h: Long, slot: Slot)

  private def decodeRectCmd(fields: Vector[(String, WitVal)]): Either[String, RawRect] =
    for
      x    <- field(fields, "x") match { case Some(WitVal.S32(v)) => Right(v); case _ => Left("x") }
      y    <- field(fields, "y") match { case Some(WitVal.S32(v)) => Right(v); case _ => Left("y") }
      w    <- field(fields, "w") match { case Some(WitVal.U32(v)) => Right(v); case _ => Left("w") }
      h    <- field(fields, "h") match { case Some(WitVal.U32(v)) => Right(v); case _ => Left("h") }
      slot <- field(fields, "slot") match
                case Some(WitVal.Enum(n)) => Slot.parse(n).toRight("slot")
                case _                    => Left("slot")
    yield RawRect(x, y, w, h, slot)

  /**
   * A rect not contained in `[0, size)` is clipped to the frame and
   * re-slotted `error`; zero area after clipping drops the draw entirely
   * (design §5). Long arithmetic avoids overflow from an oversized `u32`
   * width/height before the result narrows back to the frame's `Int` bounds.
   */
  private def clipRect(r: RawRect, size: Size): Option[Draw] =
    val x1l = r.x.toLong + r.w
    val y1l = r.y.toLong + r.h
    val contained = r.x >= 0 && r.y >= 0 && x1l <= size.w && y1l <= size.h
    val x0 = math.max(r.x.toLong, 0L)
    val y0 = math.max(r.y.toLong, 0L)
    val x1 = math.min(x1l, size.w.toLong)
    val y1 = math.min(y1l, size.h.toLong)
    val w  = x1 - x0
    val h  = y1 - y0
    if w <= 0 || h <= 0 then None
    else
      val slot = if contained then r.slot else Slot.Error
      Some(Draw.Rect(x0.toInt, y0.toInt, w.toInt, h.toInt, SlotTheme.Default(slot)))

  private def decodeTextCmd(fields: Vector[(String, WitVal)]): Either[String, (Draw.Text, Boolean)] =
    for
      x    <- field(fields, "x") match { case Some(WitVal.S32(v)) => Right(v); case _ => Left("x") }
      y    <- field(fields, "y") match { case Some(WitVal.S32(v)) => Right(v); case _ => Left("y") }
      utf8 <- field(fields, "text") match { case Some(WitVal.Str(b)) => Right(b); case _ => Left("text") }
      slot <- field(fields, "slot") match
                case Some(WitVal.Enum(n)) => Slot.parse(n).toRight("slot")
                case _                    => Left("slot")
    yield
      val (bytes, cutInput) = truncateUtf8(utf8, MaxTextByte)
      val decoded = new String(bytes, StandardCharsets.UTF_8)
      // U+FFFD replacement of a run of malformed bytes can re-expand past
      // MaxTextByte (one lone continuation byte -> one 3-byte replacement
      // char); re-truncate the decoded string itself to hold the bound.
      val (s, cutOutput) = truncateDecoded(decoded, MaxTextByte)
      (Draw.Text(x, y, s, Style(SlotTheme.Default(slot))), cutInput || cutOutput)

  private def isContinuation(b: Byte): Boolean = (b & 0xc0) == 0x80

  /** Cuts at the last code-point boundary at or before `maxBytes` bytes. */
  private def truncateUtf8(bytes: Array[Byte], maxBytes: Int): (Array[Byte], Boolean) =
    if bytes.length <= maxBytes then (bytes, false)
    else
      var end = maxBytes
      while end > 0 && isContinuation(bytes(end)) do end -= 1
      (bytes.slice(0, end), true)

  private def truncateDecoded(s: String, maxBytes: Int): (String, Boolean) =
    if s.getBytes(StandardCharsets.UTF_8).length <= maxBytes then (s, false)
    else
      var end = s.length
      while end > 0 && s.substring(0, end).getBytes(StandardCharsets.UTF_8).length > maxBytes do end -= 1
      (s.substring(0, end), true)
