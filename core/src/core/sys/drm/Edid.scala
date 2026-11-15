package core.sys.drm

/**
 * Pure EDID base-block decode (design §2 S15: "binary EDID (128 B base
 * block)"). Only the monitor name is extracted — nothing else in the block
 * is needed by this widget.
 */
object Edid:

  private val HeaderLen = 8
  private val BaseLen   = 128
  private val Descriptors = List(54, 72, 90, 108)
  private val NameTag = 0xFC
  private val TextTag = 0xFE

  private def byteAt(bytes: Array[Byte], i: Int): Int = bytes(i) & 0xff

  private def hasHeader(bytes: Array[Byte]): Boolean =
    bytes.length >= HeaderLen &&
      byteAt(bytes, 0) == 0x00 && byteAt(bytes, 7) == 0x00 &&
      (1 to 6).forall(i => byteAt(bytes, i) == 0xFF)

  /**
   * ISO-8859-1's C0 (`0x00`-`0x1F`), DEL (`0x7F`) and C1 (`0x80`-`0x9F`)
   * ranges are control characters; everything else up to `0xFF` is a
   * printable Latin-1 glyph (the font this widget draws through,
   * [[core.widget.CellFont.Spleen16x32]], covers exactly that range).
   */
  private def isPrintable(b: Byte): Boolean =
    val v = b & 0xff
    (v >= 0x20 && v <= 0x7E) || (v >= 0xA0 && v <= 0xFF)

  /**
   * One 18-byte descriptor at `off`: a display descriptor (not a detailed
   * timing) has its first two bytes zero and its fourth byte the data-type
   * tag. The 13-byte text field is trimmed at the first `0x0A`; any
   * remaining control character (or an all-blank result) rejects the whole
   * descriptor rather than returning a partial name.
   */
  private def descriptorText(bytes: Array[Byte], off: Int, tag: Int): Option[String] =
    if off + 18 > bytes.length then None
    else if byteAt(bytes, off) != 0 || byteAt(bytes, off + 1) != 0 then None
    else if byteAt(bytes, off + 3) != tag then None
    else
      val raw    = bytes.slice(off + 5, off + 18)
      val cutIdx = raw.indexWhere(b => (b & 0xff) == 0x0A)
      val text   = if cutIdx >= 0 then raw.slice(0, cutIdx) else raw
      if text.isEmpty || !text.forall(isPrintable) then None
      else Some(new String(text.map(b => (b & 0xff).toChar)).trim).filter(_.nonEmpty)

  /**
   * The manufacturer ID (bytes 8-9, big-endian): three 5-bit letters
   * (`1` = `A`), bit 15 reserved. Any letter out of `1..26` is malformed.
   */
  private def pnpId(bytes: Array[Byte]): Option[String] =
    if bytes.length < 10 then None
    else
      val v  = (byteAt(bytes, 8) << 8) | byteAt(bytes, 9)
      val c1 = (v >> 10) & 0x1F
      val c2 = (v >> 5) & 0x1F
      val c3 = v & 0x1F
      def letter(n: Int): Option[Char] = if n >= 1 && n <= 26 then Some(('A' + n - 1).toChar) else None
      for a <- letter(c1); b <- letter(c2); c <- letter(c3) yield s"$a$b$c"

  /**
   * The display's name: the first `0xFC` (name) descriptor among the four
   * at 54/72/90/108, else the first `0xFE` (unspecified text) descriptor,
   * else the PNP manufacturer id; anything short of the 128-byte base
   * block, or missing the fixed header, is `None`.
   */
  def monitorName(bytes: Array[Byte]): Option[String] =
    if bytes.length < BaseLen || !hasHeader(bytes) then None
    else
      Descriptors.flatMap(descriptorText(bytes, _, NameTag)).headOption
        .orElse(Descriptors.flatMap(descriptorText(bytes, _, TextTag)).headOption)
        .orElse(pnpId(bytes))
