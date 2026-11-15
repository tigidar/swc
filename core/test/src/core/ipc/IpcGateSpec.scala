package core.ipc

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen
import swc.ipc.*
import Capability.{Observe, Control, Privileged}

// ── IpcGate: the parse/dispatch authorize seam ──────────────────────────────

class IpcGateSpec extends ScalaCheckSuite:

  // One sample value per `IpcCommand` variant, for the completeness property
  // below — mirrors CapabilitySpec's table in swc-ipc (not reusable here:
  // that table lives in swc-ipc's test sources, not its published jar).
  private val samples: List[IpcCommand] = List(
    ListWindows,
    GetFocused,
    ListOutputs,
    GetFocusedOutput,
    GetStatus,
    Subscribe,
    CloseFocused,
    LayoutSetMasterRatio(0.6),
    LayoutSetMasterCount(2),
    FocusOutputCmd(1),
    MoveToOutputCmd(1),
    SwitchWorkspaceCmd(3),
    MoveToWorkspaceCmd(3),
    GammaSet(0.8f),
    GammaResetCmd,
    ScreenCycle(Some(5L)),
    ReloadConfigCmd,
    AgentToggle,
    Spawn(List("foot")),
    Exit,
    SetIdleTimeout(600L),
    SetScreenOffTimeout(600L),
    Chat("hello")
  )

  test("""admit(Observe, spawn) denies: required Privileged""") {
    assertEquals(
      IpcGate.admit(Observe, """{"cmd":"spawn","args":["x"]}"""),
      Left(Denied("spawn", Privileged))
    )
  }

  test("""admit(Privileged, spawn) admits""") {
    assertEquals(
      IpcGate.admit(Privileged, """{"cmd":"spawn","args":["x"]}"""),
      Right(Spawn(List("x")))
    )
  }

  test("""admit(Observe, subscribe) admits: Subscribe is Observe-tier""") {
    assertEquals(IpcGate.admit(Observe, """{"cmd":"subscribe"}"""), Right(Subscribe))
  }

  test("""admit(Observe, switch-workspace) denies: required Control""") {
    assertEquals(
      IpcGate.admit(Observe, """{"cmd":"switch-workspace","workspace":2}"""),
      Left(Denied("switch-workspace", Control))
    )
  }

  test("""admit(Control, switch-workspace) admits""") {
    assertEquals(
      IpcGate.admit(Control, """{"cmd":"switch-workspace","workspace":2}"""),
      Right(SwitchWorkspaceCmd(2))
    )
  }

  private val genGrant: Gen[Capability] = Gen.oneOf(Capability.values.toList)

  property("admit(g, \"not json\") is a parse Err for every grant") {
    forAll(genGrant) { granted =>
      IpcGate.admit(granted, "not json") match
        case Left(Err(_)) => true
        case _            => false
    }
  }

  private val genSample: Gen[IpcCommand] = Gen.oneOf(samples)

  property("admit(g, encodeCommand(c)).isRight == g.permits(Capability.of(c))") {
    forAll(genSample, genGrant) { (cmd, granted) =>
      IpcGate.admit(granted, IpcCodec.encodeCommand(cmd)).isRight == granted.permits(Capability.of(cmd))
    }
  }
