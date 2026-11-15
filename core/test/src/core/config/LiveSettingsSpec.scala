package core.config

import kyo.*
import munit.FunSuite

import core.layout.MasterStackConfig
import core.ipc.IpcDispatch
import core.output.{ConfigReload, OutputId, WorkspaceId}
import core.state.{CompositorConfig, CompositorState, EventHandler, OutputHandler, ShellEffect, TilingHandler}
import swc.ipc.Capability

/** The live keys of the config file — parse, precedence, reload through the IPC effect path. */
class LiveSettingsSpec extends FunSuite:

  private val Sys = "/etc/swc/config.json"
  private val Ov  = "/home/u/.config/swc/overrides.json"
  private val out1 = OutputId("HDMI-A-1")
  private val cfg = CompositorConfig.default

  private def parse(json: String) = LiveSettings.parse(json)

  /** The `settings` tree `nix/modules/desktop-config.nix` generates with every option at its default. */
  private val DefaultTree =
    """{"cursor":{"size":24,"theme":"Adwaita"},"decorations":"off",
      |"focus":{"borderPx":2,"colour":"#7f1d1d","indicator":"auto","shade":30},"gamma":1.0,
      |"idle":{"screenOffTimeoutSec":420,"timeoutSeconds":0},
      |"keyboard":{"repeat":{"delay":600,"rate":25},"xkb":{"layout":"us","options":"","variant":""}},
      |"layout":{"masterStack":{"count":1,"ratio":0.55}},"outputs":{},
      |"pointer":{"accelProfile":"adaptive","accelSpeed":0.0,"leftHanded":false,"naturalScroll":false},
      |"screenCycleOffSeconds":3,"startupScreenCycle":false,"terminal":"foot",
      |"touchpad":{"disableWhileTyping":true,"naturalScroll":true,"tapping":true},"windowRules":[]}""".stripMargin

  // ── parse ───────────────────────────────────────────────────────────

  test("absent or null keys and sections: None, no warning"):
    assertEquals(parse("{}"), (LiveSettings.empty, Nil))
    assertEquals(parse("""{"idle":null,"gamma":null,"layout":null,"terminal":null}"""), (LiveSettings.empty, Nil))
    assertEquals(parse("""{"idle":{},"layout":{"masterStack":{}}}"""), (LiveSettings.empty, Nil))
    assertEquals(parse("""{"layout":{"masterStack":null}}"""), (LiveSettings.empty, Nil))

  test("the full desktop-config.nix default tree parses with 0 warnings"):
    assertEquals(parse(DefaultTree), (LiveSettings(
      idleTimeoutMs = Some(0L), screenOffTimeoutMs = Some(420000L), gamma = Some(1.0f),
      masterRatio = Some(0.55), masterCount = Some(1), terminal = Some("foot")), Nil))
    assert(ConfigReload.parse(Right(DefaultTree)).isRight)

  test("the module's option defaults are the ones the fixture tree carries"):
    val nix = new String(java.nio.file.Files.readAllBytes(
      java.nio.file.Paths.get(sys.env("SWC_DESKTOP_CONFIG_NIX"))), "UTF-8")
    for d <- List("default = 420;", "default = 1.0;", "default = 0.55;", "default = \"foot\";") do
      assert(nix.contains(d), d)

  test("idle seconds go through IdleHandler.timeoutMs"):
    assertEquals(parse("""{"idle":{"timeoutSeconds":4,"screenOffTimeoutSec":0}}""")._1,
      LiveSettings(idleTimeoutMs = Some(4000L), screenOffTimeoutMs = Some(0L)))
    assertEquals(parse("""{"idle":{"timeoutSeconds":-5}}""")._1.idleTimeoutMs, Some(0L))
    assertEquals(parse("""{"idle":{"timeoutSeconds":9999999999999999}}""")._1.idleTimeoutMs, Some(2147483000L))
    assertEquals(parse("""{"idle":{"timeoutSeconds":1e30}}""")._1.idleTimeoutMs, Some(2147483000L))
    assertEquals(parse("""{"idle":{"timeoutSeconds":-1e30}}""")._1.idleTimeoutMs, Some(0L))

  test("gamma clamps as GammaSet: 0.1..1.0"):
    assertEquals(parse("""{"gamma":0.5}""")._1.gamma, Some(0.5f))
    assertEquals(parse("""{"gamma":0}""")._1.gamma, Some(0.1f))
    assertEquals(parse("""{"gamma":-3}""")._1.gamma, Some(0.1f))
    assertEquals(parse("""{"gamma":7}""")._1.gamma, Some(1.0f))

  test("master stack clamps as TilingHandler: ratio 0.1..0.9, count >= 1"):
    def ms(j: String) = parse(s"""{"layout":{"masterStack":$j}}""")._1
    assertEquals(ms("""{"ratio":0.7,"count":2}"""), LiveSettings(masterRatio = Some(0.7), masterCount = Some(2)))
    assertEquals(ms("""{"ratio":0.95}""").masterRatio, Some(0.9))
    assertEquals(ms("""{"ratio":0}""").masterRatio, Some(0.1))
    assertEquals(ms("""{"count":0}""").masterCount, Some(1))
    assertEquals(ms("""{"count":-4}""").masterCount, Some(1))
    assertEquals(ms("""{"count":99999999999}""").masterCount, Some(Int.MaxValue))

  test("terminal: a non-empty string, kept as written"):
    assertEquals(parse("""{"terminal":"/run/x/bin/alacritty"}""")._1.terminal, Some("/run/x/bin/alacritty"))

  test("every wrong type: one warning naming the key, None"):
    val cases = List(
      """{"idle":3}"""                                -> "config: idle 3 is not an object; ignored",
      """{"idle":{"timeoutSeconds":"x"}}"""           -> "config: idle.timeoutSeconds \"x\" is not a whole number of seconds; ignored",
      """{"idle":{"timeoutSeconds":1.5}}"""           -> "config: idle.timeoutSeconds 1.5 is not a whole number of seconds; ignored",
      """{"idle":{"screenOffTimeoutSec":true}}"""     -> "config: idle.screenOffTimeoutSec true is not a whole number of seconds; ignored",
      """{"gamma":"x"}"""                             -> "config: gamma \"x\" is not a number; ignored",
      """{"layout":[]}"""                             -> "config: layout an array is not an object; ignored",
      """{"layout":{"masterStack":1}}"""              -> "config: layout.masterStack 1 is not an object; ignored",
      """{"layout":{"masterStack":{"ratio":"x"}}}"""  -> "config: layout.masterStack.ratio \"x\" is not a number; ignored",
      """{"layout":{"masterStack":{"count":1.5}}}"""  -> "config: layout.masterStack.count 1.5 is not a whole number; ignored",
      """{"terminal":""}"""                           -> "config: terminal \"\" is not a non-empty command; ignored",
      """{"terminal":"  "}"""                         -> "config: terminal \"  \" is not a non-empty command; ignored",
      """{"terminal":5}"""                            -> "config: terminal 5 is not a non-empty command; ignored",
      """[]"""                                        -> "config: top level is not an object; ignored"
    )
    for (json, warning) <- cases do
      assertEquals(parse(json), (LiveSettings.empty, List(warning)), json)

  test("invalid JSON: empty and one warning"):
    val (s, w) = parse("{oops")
    assertEquals(s, LiveSettings.empty)
    assertEquals(w.size, 1)
    assert(w.head.startsWith("config: invalid JSON"), w)

  test("a bad key does not drop its good neighbours"):
    assertEquals(parse("""{"gamma":"x","idle":{"timeoutSeconds":4}}"""),
      (LiveSettings(idleTimeoutMs = Some(4000L)), List("config: gamma \"x\" is not a number; ignored")))

  // ── precedence at start-up ──────────────────────────────────────────

  test("boot: a key in the file wins over the env-seeded value; an absent key keeps it"):
    val env = cfg.copy(idleTimeoutMs = 300000L, terminalCmd = "/env/foot", screenOffTimeoutMs = 1000L)
    val booted = LiveSettings.boot(env, parse("""{"idle":{"timeoutSeconds":4},"layout":{"masterStack":{"ratio":0.7}}}""")._1)
    assertEquals(booted.idleTimeoutMs, 4000L)
    assertEquals(booted.masterStack, MasterStackConfig(0.7, 1))
    assertEquals(booted.terminalCmd, "/env/foot")
    assertEquals(booted.screenOffTimeoutMs, 1000L)

  test("boot lines name the file each key came from"):
    val merged = parse("""{"idle":{"timeoutSeconds":4,"screenOffTimeoutSec":0},"terminal":"foot"}""")._1
    val ovKeys = LiveSettings.keys(parse("""{"idle":{"timeoutSeconds":4}}""")._1)
    assertEquals(LiveSettings.bootLines(merged, ovKeys, Sys, Ov), List(
      s"[compositor] config: idle.timeoutSeconds 4 s ($Ov)",
      s"[compositor] config: idle.screenOffTimeoutSec off ($Sys)",
      s"[compositor] config: terminal foot ($Sys)"))
    assertEquals(LiveSettings.bootLines(LiveSettings.empty, Set.empty, Sys, Ov), Nil)

  test("a new output's workspaces start on the configured master stack"):
    val tuned = cfg.copy(masterStack = MasterStackConfig(0.7, 2))
    val (s, _, _) = EventHandler.run(tuned, CompositorState.empty)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))
    assert(s.outputs(out1).workspaces.values.forall(_.tilingConfig == MasterStackConfig(0.7, 2)))

  // ── reload ──────────────────────────────────────────────────────────

  private def withOutput: CompositorState =
    EventHandler.run(cfg, CompositorState.empty)(OutputHandler.addOutput(out1, 1920, 1080, 0, 0))._1

  private val running = LiveSettings.Running.of(cfg, withOutput)

  test("reload of an idle change emits exactly SetIdleTimeout(ms), as set-idle-timeout does"):
    val loaded = parse("""{"idle":{"timeoutSeconds":4}}""")._1
    assertEquals(LiveSettings.effects(running, loaded), List(ShellEffect.SetIdleTimeout(4000L)))
    val (_, ipc, _) = EventHandler.run(cfg, withOutput)(IpcDispatch.dispatch(swc.ipc.SetIdleTimeout(4L)))
    assertEquals(LiveSettings.effects(running, loaded), ipc.toList)
    val (_, effs, _) = EventHandler.run(cfg, withOutput)(LiveSettings.reload(running, loaded))
    assertEquals(effs.toList, ipc.toList)

  test("reload of screen-off and gamma emits what set-screen-off-timeout and gamma-set emit"):
    val loaded = parse("""{"idle":{"screenOffTimeoutSec":2},"gamma":0.5}""")._1
    val (_, so, _) = EventHandler.run(cfg, withOutput)(IpcDispatch.dispatch(swc.ipc.SetScreenOffTimeout(2L)))
    val (gs, g, _) = EventHandler.run(cfg, withOutput)(IpcDispatch.dispatch(swc.ipc.GammaSet(0.5f)))
    val (rs, effs, _) = EventHandler.run(cfg, withOutput)(LiveSettings.reload(running, loaded))
    assertEquals(effs.toList, so.toList ++ g.toList)
    assertEquals(rs.gammaFactor, gs.gammaFactor)

  test("reload re-applies only keys whose value differs from the running one"):
    assertEquals(LiveSettings.effects(running, parse(DefaultTree)._1), Nil)
    val (_, effs, _) = EventHandler.run(cfg, withOutput)(LiveSettings.reload(running, parse(DefaultTree)._1))
    assertEquals(effs.toList, Nil)
    assertEquals(LiveSettings.changes(running, parse(DefaultTree)._1), Nil)
    assertEquals(LiveSettings.changes(running, LiveSettings.empty), Nil)

  test("reload lines: one per changed key, old → new"):
    val loaded = parse("""{"gamma":0.5,"layout":{"masterStack":{"ratio":0.7}},"idle":{"timeoutSeconds":4}}""")._1
    assertEquals(LiveSettings.changes(running, loaded).map(LiveSettings.reloadLine), List(
      "[compositor] reload-config: idle.timeoutSeconds off → 4 s",
      "[compositor] reload-config: gamma 1.0 → 0.5",
      "[compositor] reload-config: layout.masterStack.ratio 0.55 → 0.7"))

  test("master stack: workspaces on the old default follow it, a tuned one keeps its value"):
    // Workspace 1 tuned by Super+H (ratio only); workspace 2 untouched.
    val (tuned, _, _) = EventHandler.run(cfg, withOutput)(TilingHandler.adjustMasterRatio(-0.05))
    val loaded = parse("""{"layout":{"masterStack":{"ratio":0.7,"count":2}}}""")._1
    val (s, effs, _) = EventHandler.run(cfg, tuned)(LiveSettings.reload(running, loaded))
    val ws = s.outputs(out1).workspaces
    assertEqualsDouble(ws(WorkspaceId(1)).tilingConfig.masterRatio, 0.5, 1e-9)
    assertEquals(ws(WorkspaceId(1)).tilingConfig.masterCount, 2)
    assertEquals(ws(WorkspaceId(2)).tilingConfig, MasterStackConfig(0.7, 2))
    assertEquals(effs.toList, List(ShellEffect.Retile))

  test("retarget is field by field"):
    val old = MasterStackConfig(0.55, 1)
    val now = MasterStackConfig(0.7, 3)
    assertEquals(LiveSettings.retarget(old, old, now), now)
    assertEquals(LiveSettings.retarget(MasterStackConfig(0.6, 1), old, now), MasterStackConfig(0.6, 3))
    assertEquals(LiveSettings.retarget(MasterStackConfig(0.55, 2), old, now), MasterStackConfig(0.7, 2))

  test("reload with an invalid live key keeps the running configuration, overrides file named"):
    val sys = ConfigOverrides.Read(Sys, Some(Right(DefaultTree)))
    val ov  = ConfigOverrides.Read(Ov, Some(Right("""{"gamma":"x"}""")))
    assertEquals(ConfigReload.parseLayered(sys, ov),
      Left((Ov, List("config: gamma \"x\" is not a number; ignored"))))
    assert(ConfigReload.parse(Right("""{"layout":{"masterStack":{"count":"x"}}}""")).isLeft)

  // ── The reload's tier ───────────────────────────────────────────────

  private val SysNoPriv = """{"gamma":1.0,"layout":{"masterStack":{"ratio":0.55}}}"""
  private val OvPriv    = """{"idle":{"timeoutSeconds":0,"screenOffTimeoutSec":0},"terminal":"x","gamma":0.5}"""

  /** `/etc/swc/config.json` < `overrides.json` as a reload reads them: the layered and the system-only settings. */
  private def layered(sysJson: String, ovJson: String): (LiveSettings, LiveSettings) =
    val l = ConfigOverrides.layer(ConfigOverrides.Read(Sys, Some(Right(sysJson))), ConfigOverrides.Read(Ov, Some(Right(ovJson))))
    (parse(l.json.get)._1, parse(sysJson)._1)

  private val tunedRunning = running.copy(idleTimeoutMs = 300000L, screenOffTimeoutMs = 600000L, terminal = "foot")

  test("privilegedKeys: the two timeouts (Privileged IPC setters) and terminal (exec)"):
    assertEquals(LiveSettings.privilegedKeys, List("idle.timeoutSeconds", "idle.screenOffTimeoutSec", "terminal"))
    assertEquals(Capability.of(swc.ipc.SetIdleTimeout(0)), Capability.Privileged)
    assertEquals(Capability.of(swc.ipc.SetScreenOffTimeout(0)), Capability.Privileged)

  test("Control: overrides' privileged keys refused, gamma applied, running timeouts and terminal unchanged"):
    val (l, s) = layered(SysNoPriv, OvPriv)
    val (applied, refused) = LiveSettings.atTier(Capability.Control, tunedRunning, l, s)
    assertEquals(refused, LiveSettings.privilegedKeys)
    val now = LiveSettings.merge(tunedRunning, applied)
    assertEquals(now.gamma, 0.5f)
    assertEquals((now.idleTimeoutMs, now.screenOffTimeoutMs, now.terminal), (300000L, 600000L, "foot"))
    assertEquals(LiveSettings.effects(tunedRunning, applied), List(ShellEffect.SetGamma(0.5f)))
    assertEquals(refused.map(ConfigReload.privilegedNotApplied), List(
      "idle.timeoutSeconds (needs privileged)", "idle.screenOffTimeoutSec (needs privileged)", "terminal (needs privileged)"))

  test("Observe is below Privileged too"):
    val (l, s) = layered(SysNoPriv, OvPriv)
    assertEquals(LiveSettings.atTier(Capability.Observe, tunedRunning, l, s)._2, LiveSettings.privilegedKeys)

  test("Privileged: everything applies, nothing refused"):
    val (l, s) = layered(SysNoPriv, OvPriv)
    val (applied, refused) = LiveSettings.atTier(Capability.Privileged, tunedRunning, l, s)
    assertEquals((applied, refused), (l, Nil))
    val now = LiveSettings.merge(tunedRunning, applied)
    assertEquals((now.idleTimeoutMs, now.screenOffTimeoutMs, now.terminal, now.gamma), (0L, 0L, "x", 0.5f))

  test("Control: the system file's privileged keys apply"):
    val (l, s) = layered("""{"idle":{"timeoutSeconds":60},"terminal":"alacritty"}""", """{"gamma":0.5}""")
    val (applied, refused) = LiveSettings.atTier(Capability.Control, tunedRunning, l, s)
    assertEquals(refused, Nil)
    val now = LiveSettings.merge(tunedRunning, applied)
    assertEquals((now.idleTimeoutMs, now.terminal, now.gamma), (60000L, "alacritty", 0.5f))

  test("Control: an overrides value over the system's falls back to the system's, refused"):
    val (l, s) = layered("""{"idle":{"timeoutSeconds":60}}""", """{"idle":{"timeoutSeconds":0}}""")
    val (applied, refused) = LiveSettings.atTier(Capability.Control, tunedRunning, l, s)
    assertEquals(refused, List("idle.timeoutSeconds"))
    assertEquals(applied.idleTimeoutMs, Some(60000L))

  test("Control: an overrides value that changes nothing is not refused"):
    val (l, s) = layered(SysNoPriv, """{"idle":{"timeoutSeconds":300},"terminal":"foot"}""")
    assertEquals(LiveSettings.atTier(Capability.Control, tunedRunning, l, s)._2, Nil)
