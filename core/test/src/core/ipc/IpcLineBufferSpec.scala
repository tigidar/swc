package core.ipc

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen
import IpcLineBuffer.Fed

// ── IpcLineBuffer: a request line across reads ──────────────────────────────

class IpcLineBufferSpec extends ScalaCheckSuite:

  private def bytes(s: String): Vector[Byte] = s.getBytes("UTF-8").toVector

  /** Feeds the chunks in order until one of them ends the line. */
  private def feedAll(chunks: List[String]): Fed =
    chunks.foldLeft[Fed](Fed.Pending(IpcLineBuffer.empty)) {
      case (Fed.Pending(pending), chunk) => IpcLineBuffer.feed(pending, bytes(chunk))
      case (done, _)                     => done
    }

  private def pendingText(fed: Fed): String = fed match
    case Fed.Pending(p) => new String(p.toArray, "UTF-8")
    case other          => fail(s"expected Pending, got $other")

  test("one line in one feed") {
    assertEquals(feedAll(List("{\"cmd\":\"get-status\"}\n")), Fed.Line("{\"cmd\":\"get-status\"}"))
  }

  test("one line over three feeds") {
    val first  = feedAll(List("{\"cmd\""))
    val second = feedAll(List("{\"cmd\"", ":\"get-"))
    assertEquals(pendingText(first), "{\"cmd\"")
    assertEquals(pendingText(second), "{\"cmd\":\"get-")
    assertEquals(feedAll(List("{\"cmd\"", ":\"get-", "status\"}\n")), Fed.Line("{\"cmd\":\"get-status\"}"))
  }

  test("a newline in the last byte") {
    assertEquals(feedAll(List("abc", "\n")), Fed.Line("abc"))
  }

  test("a multi-byte character split across two feeds decodes whole") {
    val all = "é\n".getBytes("UTF-8")
    val fed = IpcLineBuffer.feed(all.take(1).toVector, all.drop(1).toVector)
    assertEquals(fed, Fed.Line("é"))
  }

  test("bytes after the newline are ignored") {
    assertEquals(feedAll(List("first\nsecond\nthird")), Fed.Line("first"))
  }

  test("an empty line is an empty Line, not Pending") {
    assertEquals(feedAll(List("\n")), Fed.Line(""))
  }

  test("4095 bytes are accepted, with a newline and still pending without one") {
    val max = "x" * 4095
    assertEquals(pendingText(feedAll(List(max))), max)
    assertEquals(feedAll(List(max + "\n")), Fed.Line(max))
    assertEquals(feedAll(List(max, "\n")), Fed.Line(max))
  }

  test("4096 bytes without a newline are too long, in one feed or across two") {
    assertEquals(feedAll(List("x" * 4096)), Fed.TooLong)
    assertEquals(feedAll(List("x" * 4095, "x")), Fed.TooLong)
    assertEquals(feedAll(List("x" * 2048, "x" * 2048)), Fed.TooLong)
  }

  test("4096 bytes before a newline are too long") {
    assertEquals(feedAll(List("x" * 4096 + "\n")), Fed.TooLong)
    assertEquals(feedAll(List("x" * 4000, "x" * 96 + "\nrest")), Fed.TooLong)
  }

  test("EOF with pending bytes gives them as the line") {
    assertEquals(IpcLineBuffer.atEof(bytes("{\"cmd\":\"get-status\"}")), Some("{\"cmd\":\"get-status\"}"))
  }

  test("EOF with nothing pending gives no line") {
    assertEquals(IpcLineBuffer.atEof(IpcLineBuffer.empty), None)
  }

  property("any split of a line into feeds gives the same Line") {
    val line = "{\"cmd\":\"spawn\",\"args\":[\"foot\"]}"
    forAll(Gen.listOf(Gen.choose(0, line.length))) { cuts =>
      val edges  = (0 :: cuts ::: List(line.length)).sorted
      val chunks = edges.zip(edges.tail).map((a, b) => line.substring(a, b))
      assertEquals(feedAll(chunks :+ "\n"), Fed.Line(line))
    }
  }
