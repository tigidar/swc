package core.panel

import munit.FunSuite

import swc.ipc.*

class StatusFramesSpec extends FunSuite:

  private val status = StatusResponse(List(OutputStatusInfo("DP-1", true, 2, List(1, 2), Some("foot"), "tile")))

  private def env(r: IpcResponse, tier: Capability = Capability.Observe) =
    IpcCodec.encodeEnvelope(Envelope(tier, r))

  private def isFatal(f: StatusFrame) = f match
    case StatusFrame.Fatal(_) => true
    case _                    => false

  test("an enveloped status line is Status with its tier"):
    assertEquals(StatusFrames.classify(env(status)), StatusFrame.Status(status, Capability.Observe))

  test("the tier is the envelope's, not assumed"):
    assertEquals(StatusFrames.classify(env(status, Capability.Control)), StatusFrame.Status(status, Capability.Control))

  test("an enveloped alarm line is Ignore(alarm)"):
    val alarm = Alarm(Alarm.IpcDenied, Sockets.Observe, Capability.Observe, 4242, Some("spawn"), Some(Capability.Privileged))
    assertEquals(StatusFrames.classify(env(alarm)), StatusFrame.Ignore("alarm"))

  test("any other enveloped reply is Ignore with its wire type"):
    assertEquals(StatusFrames.classify(env(Ok)), StatusFrame.Ignore("ok"))

  test("an enveloped denied is Fatal"):
    val got = StatusFrames.classify(env(Denied("subscribe", Capability.Control)))
    assert(isFatal(got), got)

  test("an enveloped err is Fatal"):
    val got = StatusFrames.classify(env(Err("unknown command")))
    assert(isFatal(got), got)

  test("a status line with no tier (a pre-envelope server) is Fatal"):
    val got = StatusFrames.classify("""{"type":"status","outputs":[]}""")
    assert(isFatal(got), got)

  test("garbage is Fatal"):
    val got = StatusFrames.classify("garbage")
    assert(isFatal(got), got)
