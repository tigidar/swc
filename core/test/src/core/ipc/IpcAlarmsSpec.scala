package core.ipc

import munit.FunSuite
import swc.ipc.*
import Capability.{Observe, Control, Privileged}

// ── IpcAlarms: the greppable log line for an Alarm ──────────────────────────

class IpcAlarmsSpec extends FunSuite:

  test("ipc-denied — exact line") {
    val a = Alarm(Alarm.IpcDenied, "swc-ro.sock", Observe, 4242, command = Some("spawn"), required = Some(Privileged))
    assertEquals(
      IpcAlarms.logLine(a),
      "[ipc] ALARM kind=ipc-denied socket=swc-ro.sock granted=observe pid=4242 cmd=spawn required=privileged"
    )
  }

  test("ipc-peer-uid — exact line") {
    val a = Alarm(Alarm.IpcPeerUid, "swc.sock", Privileged, 1234, detail = Some("uid=1001"))
    assertEquals(
      IpcAlarms.logLine(a),
      "[ipc] ALARM kind=ipc-peer-uid socket=swc.sock granted=privileged pid=1234 detail=uid=1001"
    )
  }

  test("ipc-parse-error — exact line") {
    val a = Alarm(Alarm.IpcParseError, "swc-ctl.sock", Control, 777, detail = Some("unexpected end of input"))
    assertEquals(
      IpcAlarms.logLine(a),
      "[ipc] ALARM kind=ipc-parse-error socket=swc-ctl.sock granted=control pid=777 detail=unexpected end of input"
    )
  }

  test("ipc-line-too-long — exact line, no optional fields") {
    val a = Alarm(Alarm.IpcLineTooLong, "swc-ro.sock", Observe, 55)
    assertEquals(
      IpcAlarms.logLine(a),
      "[ipc] ALARM kind=ipc-line-too-long socket=swc-ro.sock granted=observe pid=55"
    )
  }

  test("detail containing newlines renders them as spaces") {
    val a = Alarm(Alarm.IpcParseError, "swc.sock", Privileged, 1, detail = Some("a\nb"))
    assertEquals(
      IpcAlarms.logLine(a),
      "[ipc] ALARM kind=ipc-parse-error socket=swc.sock granted=privileged pid=1 detail=a b"
    )
  }

  test("detail containing carriage returns renders them as spaces") {
    val a = Alarm(Alarm.IpcParseError, "swc.sock", Privileged, 1, detail = Some("a\r\nb"))
    assertEquals(
      IpcAlarms.logLine(a),
      "[ipc] ALARM kind=ipc-parse-error socket=swc.sock granted=privileged pid=1 detail=a  b"
    )
  }

  test("detail longer than 200 characters is cut to 200") {
    val long = "x" * 500
    val a    = Alarm(Alarm.IpcParseError, "swc.sock", Privileged, 1, detail = Some(long))
    val line = IpcAlarms.logLine(a)
    val rendered = line.stripPrefix(
      "[ipc] ALARM kind=ipc-parse-error socket=swc.sock granted=privileged pid=1 detail="
    )
    assertEquals(rendered.length, 200)
    assertEquals(rendered, "x" * 200)
  }

  // ── parseErrorDetail: the hex dump is gone, the sent line is in ──

  private def detailFor(line: String): String =
    IpcCodec.parse(line) match
      case Left(msg)  => IpcAlarms.parseErrorDetail(msg, line)
      case Right(cmd) => fail(s"expected a parse error for [$line], got $cmd")

  test("parseErrorDetail(hello) — no hex dump, holds the error clause and the sent line") {
    val detail = detailFor("hello")
    assert(!detail.contains("+--"), s"still has the hex-dump border: $detail")
    assert(!detail.contains("buf:"), s"still has the raw buf: tag: $detail")
    assert(detail.contains("expected '{'"), s"lost the error clause: $detail")
    assert(detail.contains("line: hello"), s"lost the sent line: $detail")
    assert(detail.length <= 200, s"over 200 chars: ${detail.length}")
  }

  test("""parseErrorDetail({"cmd":) — no hex dump, holds the error clause and the sent line""") {
    val detail = detailFor("""{"cmd":""")
    assert(!detail.contains("+--"), s"still has the hex-dump border: $detail")
    assert(!detail.contains("buf:"), s"still has the raw buf: tag: $detail")
    assert(detail.contains("unexpected end of input"), s"lost the error clause: $detail")
    assert(detail.contains("""line: {"cmd":"""), s"lost the sent line: $detail")
    assert(detail.length <= 200, s"over 200 chars: ${detail.length}")
  }
