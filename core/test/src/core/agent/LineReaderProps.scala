package core.agent

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

import core.ipc.ChatEvent

/** Chunk-split invariance, overlong-line recovery, totality; `AgentLink.decode`'s three outcomes. */
class LineReaderProps extends ScalaCheckSuite:

  private type Out = Either[LinkEvent.Malformed, String]

  private val tooLong: Out = Left(LinkEvent.Malformed("line too long"))
  private val tooLongGraph: Out = Left(LinkEvent.Malformed("graph too long"))

  private val line: Gen[String] =
    Gen.listOf(Gen.frequency(8 -> Gen.alphaNumChar, 1 -> Gen.const(' '), 1 -> Gen.choose('¡', 'ÿ'), 1 -> Gen.choose('一', '龥')))
      .map(_.mkString)

  private val graphPrefix = "{\"type\":\"graph\""

  /** A `graph` line of exactly `n` bytes (`n >= graphPrefix.length`). */
  private def graphLineOfLength(n: Int): String = graphPrefix + ("x" * (n - graphPrefix.length))

  /** Cut `bytes` at arbitrary points. */
  private def chunks(bytes: Array[Byte]): Gen[List[Array[Byte]]] =
    Gen.listOf(Gen.choose(0, bytes.length)).map { cuts =>
      val at = (0 :: cuts.sorted) :+ bytes.length
      at.zip(at.tail).map((from, until) => bytes.slice(from, until))
    }

  /** Same as `chunks`, bounded to at most 8 cuts — `bytes` can be megabytes long here. */
  private def fewChunks(bytes: Array[Byte]): Gen[List[Array[Byte]]] =
    Gen.choose(0, 8).flatMap(k => Gen.listOfN(k, Gen.choose(0, bytes.length))).map { cuts =>
      val at = (0 :: cuts.sorted) :+ bytes.length
      at.zip(at.tail).map((from, until) => bytes.slice(from, until))
    }

  private def run(parts: List[Array[Byte]], from: LineReader = LineReader()): (LineReader, Vector[Out]) =
    parts.foldLeft((from, Vector.empty[Out])) { case ((r, acc), c) =>
      val (next, out) = r.feed(c)
      (next, acc ++ out)
    }

  property("arbitrary chunks split at arbitrary points reassemble to the same lines") {
    forAll(Gen.listOf(line)) { lines =>
      val bytes = lines.map(_ + "\n").mkString.getBytes("UTF-8")
      forAll(chunks(bytes)) { parts =>
        val (end, out) = run(parts)
        (out == lines.map(Right(_)).toVector) && end.partial.isEmpty
      }
    }
  }

  property("an overlong line yields one Malformed, the next line is read intact, at any split") {
    forAll(Gen.choose(1, 200), line, Gen.choose(1, 8)) { (over, next, tail) =>
      val bytes = ("x" * (LineReader.MaxLine + over) + "\n" + next + "\n" + "y" * tail).getBytes("UTF-8")
      forAll(chunks(bytes)) { parts =>
        val (end, out) = run(parts)
        (out == Vector(tooLong, Right(next))) && (end.partial.length == tail)
      }
    }
  }

  property("never throws, and the buffer stays within the applicable cap, on arbitrary bytes") {
    val big = Gen.listOf(Gen.oneOf(
      Gen.choose(0, 512).flatMap(n => Gen.listOfN(n, Gen.choose(Byte.MinValue, Byte.MaxValue)).map(_.toArray)),
      Gen.choose(1, 2 * LineReader.MaxLine).map(n => Array.fill[Byte](n)('x'.toByte)),
      Gen.choose(LineReader.MaxLine, 3 * LineReader.MaxLine).map(n => graphLineOfLength(n).getBytes("UTF-8"))))
    forAll(big) { parts =>
      val ends = parts.scanLeft(LineReader())((r, c) => r.feed(c)._1)
      ends.forall { r =>
        val cap = if r.graphMatch == LineReader.GraphPrefixLength then LineReader.MaxGraphLine else LineReader.MaxLine
        r.partial.length <= cap
      }
    }
  }

  property("chunk-split invariance holds with graph lines between 64 KiB and 4 MiB in the stream") {
    forAll(Gen.oneOf(LineReader.MaxLine + 1, LineReader.MaxLine + 1000, 500000, LineReader.MaxGraphLine), line) { (len, tail) =>
      val graph = graphLineOfLength(len)
      val bytes = (graph + "\n" + tail + "\n").getBytes("UTF-8")
      forAll(fewChunks(bytes)) { parts =>
        val (end, out) = run(parts)
        (out == Vector(Right(graph), Right(tail))) && end.partial.isEmpty
      }
    }
  }

  test("a 70 000-byte graph line is delivered whole") {
    val g = graphLineOfLength(70000)
    assertEquals(LineReader().feed((g + "\n").getBytes("UTF-8"))._2, Vector[Out](Right(g)))
  }

  test("""a 70 000-byte text line is still Malformed("line too long")""") {
    val t = "y" * 70000
    assertEquals(LineReader().feed((t + "\n").getBytes("UTF-8"))._2, Vector(tooLong))
  }

  test("""a graph line over 4 MiB is Malformed("graph too long"), the next line is read""") {
    val over = graphLineOfLength(LineReader.MaxGraphLine + 10)
    val bytes = (over + "\nok\n").getBytes("UTF-8")
    assertEquals(LineReader().feed(bytes)._2, Vector(tooLongGraph, Right("ok")))
  }

  /** `bytes` in `n`-byte slices, as `SocketLink.fill` reads them. */
  private def slices(bytes: Array[Byte], n: Int): List[Array[Byte]] = bytes.grouped(n).toList

  test("graph lines at and over 4 MiB, fed in 4096-byte slices, are linear (< 3 s, was ~11 s)") {
    val atCap = graphLineOfLength(LineReader.MaxGraphLine)
    val over  = graphLineOfLength(LineReader.MaxGraphLine + 1)
    val bytes = (atCap + "\n" + over + "\nok\n").getBytes("UTF-8")
    val t0 = System.nanoTime()
    val (end, out) = run(slices(bytes, 4096))
    val ms = (System.nanoTime() - t0) / 1000000
    assertEquals(out, Vector[Out](Right(atCap), tooLongGraph, Right("ok")))
    assert(end.partial.isEmpty)
    assert(ms < 3000, s"$ms ms for ${bytes.length} bytes")
  }

  test("the carried partial line spans slices and is reported whole") {
    val (r, out) = run(slices("abcdefghij".getBytes("UTF-8"), 3))
    assertEquals(out, Vector.empty[Out])
    assertEquals(new String(r.partial.toArray, "UTF-8"), "abcdefghij")
    assertEquals(r.pendingLen, 10)
  }

  test("a line of exactly MaxLine bytes is a line; one byte more is not") {
    val exact = "x" * LineReader.MaxLine
    assertEquals(LineReader().feed((exact + "\n").getBytes("UTF-8"))._2, Vector[Out](Right(exact)))
    assertEquals(LineReader().feed((exact + "x\n").getBytes("UTF-8"))._2, Vector(tooLong))
  }

  test("an overlong line with no newline yet reports once, not once per chunk") {
    val chunk = Array.fill[Byte](LineReader.MaxLine)('x'.toByte)
    val (r, first) = run(List(chunk, chunk))
    val (_, second) = run(List(chunk, "\nok\n".getBytes("UTF-8")), r)
    assertEquals(first, Vector(tooLong))
    assertEquals(second, Vector[Out](Right("ok")))
  }

  test("invalid UTF-8 decodes to replacement characters, it does not throw") {
    val (_, out) = LineReader().feed(Array[Byte](0xFF.toByte, 0xC0.toByte, '\n'.toByte))
    assert(out.head.exists(_.forall(_ == '�')), out)
  }

  // ── AgentLink.decode ──

  test("decode: an event line is an Event") {
    assertEquals(AgentLink.decode("""{"type":"text","id":3,"text":"hi"}"""),
      Right(LinkEvent.Event(ChatEvent.Text(3L, "hi"))))
  }

  test("decode: an unknown type is logged and ignored, not an error line") {
    val r = AgentLink.decode("""{"type":"status","model":"stub"}""")
    assert(r.left.exists(_.startsWith("unknown type")), r)
  }

  test("decode: a blank line is ignored") {
    assertEquals(AgentLink.decode("  "), Left("blank line"))
  }

  test("decode: not JSON is Malformed, on one line, without the hex dump of the input") {
    AgentLink.decode("this is not json") match
      case Right(LinkEvent.Malformed(reason)) =>
        assert(!reason.contains("\n"), reason)
        assert(!reason.contains("this is"), reason)
      case other => fail(s"want Malformed, got $other")
  }
