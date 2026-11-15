package core.widget

import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import munit.FunSuite
import pixfont.Blit.Clip

/**
 * The pixel gate on swc's side. Every pixfont fixture
 * (`pixfont/font/test/resources/fixtures/<case>.draws`, the draw lists
 * swc's core produced at `f680ed29b` in the deleted `DrawWire` form, and
 * `<case>.argb`, the deleted C loop's output) is rebuilt as a `Vector[Draw]`
 * and replayed through [[Raster.ints]]; the pixels must equal the `.argb`
 * bytes exactly. The parser is `pixfont.Fixtures.parse`, copied (pixfont's
 * tests are not on swc's classpath).
 *
 * The fixture dir comes from `SWC_PIXFONT_FIXTURES` (`build.mill` `forkEnv`)
 * or, failing that, `../pixfont/...` from the working directory. A missing
 * sibling fails the suite: the checkout is broken the same way `build.mill`'s
 * `sources` would be.
 */
class RasterSpec extends FunSuite:

  // ── the `.draws` form (pixfont `Fixtures.scala`) ──

  private enum Cmd:
    case Rect(x: Int, y: Int, w: Int, h: Int, argb: Int)
    /** `kind` 1 = text, 2 = glyphs. */
    case Run(kind: Int, x: Int, y: Int, argb: Int, bytes: Array[Byte])

  private final case class Fixture(name: String, bw: Int, bh: Int, clip: Clip, first: Int, last: Int, cmds: Vector[Cmd])

  private def parse(name: String, text: String): Fixture =
    var bw = -1; var bh = -1; var clip: Clip = null; var first = -1; var last = -1
    val cmds = Vector.newBuilder[Cmd]
    def argb(s: String): Int = java.lang.Long.parseLong(s, 16).toInt
    def hex(s: String): Array[Byte] =
      if s == "-" then Array.emptyByteArray
      else Array.tabulate(s.length / 2)(i => Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16).toByte)
    text.linesIterator.map(_.trim).filter(l => l.nonEmpty && !l.startsWith("#")).foreach { line =>
      val f = line.split("\\s+")
      f(0) match
        case "size"   => bw = f(1).toInt; bh = f(2).toInt
        case "clip"   => clip = Clip(f(1).toInt, f(2).toInt, f(3).toInt, f(4).toInt)
        case "range"  => first = f(1).toInt; last = f(2).toInt
        case "rect"   => cmds += Cmd.Rect(f(1).toInt, f(2).toInt, f(3).toInt, f(4).toInt, argb(f(5)))
        case "text"   => cmds += Cmd.Run(1, f(1).toInt, f(2).toInt, argb(f(3)), hex(f(4)))
        case "glyphs" => cmds += Cmd.Run(2, f(1).toInt, f(2).toInt, argb(f(3)), hex(f(4)))
        case other    => sys.error(s"$name: unknown command `$other`")
    }
    require(bw > 0 && bh > 0 && clip != null && first >= 0 && last >= first, s"$name: size/clip/range missing")
    Fixture(name.stripSuffix(".draws"), bw, bh, clip, first, last, cmds.result())

  private def decodeArgb(bytes: Array[Byte]): Array[Int] =
    require(bytes.length % 4 == 0, s"argb length ${bytes.length}")
    Array.tabulate(bytes.length / 4) { i =>
      (bytes(4 * i) & 0xff) | ((bytes(4 * i + 1) & 0xff) << 8) | ((bytes(4 * i + 2) & 0xff) << 16) | ((bytes(4 * i + 3) & 0xff) << 24)
    }

  // ── loading ──

  private val dir: File =
    val d = sys.env.get("SWC_PIXFONT_FIXTURES").map(File(_))
      .getOrElse(File("../pixfont/font/test/resources/fixtures"))
    assert(d.isDirectory, s"pixfont fixtures not found at $d (SWC_PIXFONT_FIXTURES, or ../pixfont from ${File(".").getAbsolutePath})")
    d

  private def bytes(name: String): Array[Byte] = Files.readAllBytes(File(dir, name).toPath)

  private val manifest: Vector[String] =
    String(bytes("SHA256SUMS"), UTF_8).linesIterator
      .map(_.trim).filter(_.nonEmpty)
      .map(_.split("\\s+").last).filter(_.endsWith(".draws")).toVector.sorted

  /**
   * The fixture's draw list as `Draw`s. A byte outside the fixture's
   * `range` becomes code 0 (as the C `continue` and pixfont's `has(0)` both
   * skip it). A byte below 32 is skipped by every header and by pixfont
   * alike; a byte above `last` is the one place the deleted 32..126
   * compositor header is still modelled — the second value says whether
   * the fixture needed that.
   */
  private def draws(f: Fixture): (Vector[Draw], Boolean) =
    var clipped = false
    def code(b: Byte): Int =
      val c = b & 0xff
      if c > f.last then { clipped = true; 0 } else if c < f.first then 0 else c
    val ds = f.cmds.map {
      case Cmd.Rect(x, y, w, h, argb)      => Draw.Rect(x, y, w, h, Colour.argb(argb.toLong & 0xffffffffL))
      case Cmd.Run(1, x, y, argb, bs)      =>
        Draw.Text(x, y, String(bs.map(b => code(b).toChar)), Style(Colour.argb(argb.toLong & 0xffffffffL)))
      case Cmd.Run(_, x, y, argb, bs)      =>
        Draw.Glyphs(x, y, bs.toVector.map(code), Style(Colour.argb(argb.toLong & 0xffffffffL)))
    }
    (ds, clipped)

  private def firstDiff(f: Fixture, a: Array[Int], b: Array[Int]): String =
    if a.length != b.length then s"length ${a.length} vs ${b.length}"
    else
      var i = 0
      while i < a.length && a(i) == b(i) do i += 1
      if i == a.length then "equal"
      else f"${f.name}: first diff at (${i % f.bw}, ${i / f.bw}): ${a(i)}%08x vs ${b(i)}%08x; ${a.indices.count(j => a(j) != b(j))} pixels differ"

  // ── the gate ──

  test("the manifest lists the 20 fixture cases") {
    assertEquals(manifest.length, 20)
  }

  for name <- manifest do
    test(s"replay $name through Raster.ints == the C oracle's .argb") {
      val f        = parse(name, String(bytes(name), UTF_8))
      val expected = decodeArgb(bytes(f.name + ".argb"))
      assertEquals(expected.length, f.bw * f.bh, s"${f.name}.argb size")
      val (ds, _)  = draws(f)
      val px       = new Array[Int](f.bw * f.bh)
      Raster.ints(px, f.bw, f.bh, f.clip, ds)
      assert(java.util.Arrays.equals(px, expected), firstDiff(f, px, expected))
    }

  test("only codes-ascii needs the deleted 32..126 header modelled: every other compositor case is ASCII") {
    val clipped = manifest.map(n => parse(n, String(bytes(n), UTF_8))).filter(f => draws(f)._2).map(_.name)
    assertEquals(clipped, Vector("codes-ascii"))
  }

  test("a run straddling the clip: cells past x1 terminate, cells left of x0 are skipped, bytes 0x80..0x9F leave the background") {
    val bg = Colour.argb(0xff303030L)
    val fg = Colour.argb(0xffcdd6f4L)
    val px = Array.fill(96 * 40)(0)
    Raster.ints(px, 96, 40, Clip(0, 0, 96, 40), Vector(
      Draw.Rect(0, 0, 96, 40, bg),
      Draw.Glyphs(0, 0, Vector(0x00, 0x7F, 0x9F, 0xA4, 0xFF), Style(fg)),
      Draw.Text(-16, 4, "AB", Style(fg)),
      Draw.Text(80, 4, "CD", Style(fg))
    ))
    // Cells 1 and 2 (0x7F 0x9F) are untouched background (cell 0 is under the B below); ¤ and ÿ draw.
    assert((16 until 48).forall(x => px(16 * 96 + x) == bg.value))
    assert((48 until 96).exists(x => px(16 * 96 + x) == fg.value))
    // "AB" at x = -16: the A is wholly left of the clip (walked, no effect), the B lands at 0..15.
    assert((0 until 16).exists(x => px(20 * 96 + x) == fg.value))
    // "CD" at 80: C draws at 80..95, D's gx = 96 >= x1 terminates the run.
    assert((80 until 96).exists(x => px(20 * 96 + x) == fg.value))
  }

  test("a character above 0xFF draws as `?` (the one-byte rule kept for the port)") {
    val fg = Colour.argb(0xffffffffL)
    val a  = new Array[Int](16 * 32)
    val b  = new Array[Int](16 * 32)
    Raster.ints(a, 16, 32, Clip.of(16, 32), Vector(Draw.Text(0, 0, "中", Style(fg))))
    Raster.ints(b, 16, 32, Clip.of(16, 32), Vector(Draw.Text(0, 0, "?", Style(fg))))
    assert(a.exists(_ == fg.value))
    assert(java.util.Arrays.equals(a, b))
  }

  test("Spleen 8x16 draws 8-pixel cells from its own glyph rows") {
    val fg   = Colour.argb(0xffffffffL)
    val font = CellFont.Spleen8x16
    val px   = new Array[Int](16 * 16)
    Raster.ints(px, 16, 16, Clip.of(16, 16), Vector(Draw.Text(0, 0, "AB", Style(fg))), font)
    def expected(ch: Char, cell: Int): Unit =
      val rows = font.font.rows(ch.toInt).get
      for y <- 0 until 16; x <- 0 until 8 do
        val ink = ((rows(y) >>> (7 - x)) & 1) == 1
        assertEquals(px(y * 16 + cell * 8 + x) == fg.value, ink, s"$ch at ($x, $y)")
    expected('A', 0)
    expected('B', 1)
    assertEquals((font.w, font.h), (8, 16))
    // The same run in the default font is a different raster (16-pixel cells, clipped to the buffer).
    val big = new Array[Int](16 * 16)
    Raster.ints(big, 16, 16, Clip.of(16, 16), Vector(Draw.Text(0, 0, "AB", Style(fg))))
    assert(!java.util.Arrays.equals(px, big))
  }
