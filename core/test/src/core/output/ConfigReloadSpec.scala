package core.output

import munit.FunSuite
import core.config.ConfigOverrides
import swc.ipc.{Err, Ok}

import ConfigReload.{Commit, Loaded}
import OutputConfig.{Mode, Transform}

/** `reload-config` re-reads the desktop config all or nothing. */
class ConfigReloadSpec extends FunSuite:

  private val good =
    """{"outputs":{"DP-1":{"mode":"2560x1440@144","transform":"90","position":{"x":0,"y":0}},
      |"HDMI-A-1":{"position":{"x":1440,"y":0}}},
      |"startupScreenCycle":true,"screenCycleOffSeconds":5}""".stripMargin

  test("a valid file: every output entry and the screen-cycle keys") {
    val Right(Loaded(outputs, cycle)) = ConfigReload.parse(Right(good)): @unchecked
    assertEquals(outputs.keySet, Set("DP-1", "HDMI-A-1"))
    assertEquals(outputs("DP-1").mode, Some(Mode(2560, 1440, 144000)))
    assertEquals(outputs("DP-1").transform, Some(Transform.Rot90))
    assertEquals(outputs("HDMI-A-1").position, Some((1440, 0)))
    assertEquals(cycle, ScreenCycleConfig(startup = true, offSeconds = 5L))
  }

  test("no outputs key: an empty map, not an error") {
    assertEquals(ConfigReload.parse(Right("{}")), Right(Loaded(Map.empty, ScreenCycleConfig.default)))
  }

  test("invalid JSON: one error, nothing loaded") {
    val r = ConfigReload.parse(Right("""{"outputs":{"DP-1":"""))
    assert(r.isLeft)
    assertEquals(r.left.toOption.get.size, 1)
    assert(r.left.toOption.get.head.startsWith("config: invalid JSON"), r)
  }

  test("top level not an object: one error") {
    assertEquals(ConfigReload.parse(Right("[]")), Left(List("config: top level is not an object; ignored")))
  }

  test("one bad field: an error, the good entries are not applied (no partial apply)") {
    val r = ConfigReload.parse(Right(
      """{"outputs":{"DP-1":{"transform":"45"},"HDMI-A-1":{"position":{"x":1440,"y":0}}}}"""))
    assertEquals(r.left.toOption.map(_.size), Some(1))
    assert(r.left.toOption.get.head.contains("DP-1: transform"), r)
  }

  test("a bad screen-cycle key is an error too") {
    val r = ConfigReload.parse(Right("""{"screenCycleOffSeconds":-1}"""))
    assert(r.left.toOption.exists(_.exists(_.contains("screenCycleOffSeconds"))), r)
  }

  test("an unreadable file: the reason, prefixed") {
    assertEquals(ConfigReload.parse(Left("cannot read /etc/swc/config.json: gone")),
      Left(List("config: cannot read /etc/swc/config.json: gone")))
  }

  // ── Every other section reader's warnings fail the reload too ─

  test("a bad pointer value is an error") {
    val r = ConfigReload.parse(Right("""{"pointer":{"accelSpeed":"x"}}"""))
    assert(r.left.toOption.exists(_.exists(_.contains("pointer.accelSpeed"))), r)
  }

  test("a bad focus value is an error") {
    val r = ConfigReload.parse(Right("""{"focus":{"indicator":"nope"}}"""))
    assert(r.left.toOption.exists(_.nonEmpty), r)
  }

  test("a bad windowRules entry is an error") {
    val r = ConfigReload.parse(Right("""{"windowRules":"nope"}"""))
    assert(r.left.toOption.exists(_.exists(_.contains("windowRules"))), r)
  }

  test("a bad agent value is an error; XDG_RUNTIME_DIR is passed through, not read from the environment") {
    val r = ConfigReload.parse(Right("""{"agent":{"command":"nope"}}"""), runtimeDir = Some("/run/user/1000"))
    assert(r.left.toOption.exists(_.exists(_.contains("agent.command"))), r)
  }

  test("a bad decorations value is an error") {
    val r = ConfigReload.parse(Right("""{"decorations":"nope"}"""))
    assert(r.left.toOption.exists(_.exists(_.contains("decorations"))), r)
  }

  test("a bad ipcSockets value is an error") {
    val r = ConfigReload.parse(Right("""{"ipcSockets":{"swc.sock":"nope"}}"""))
    assert(r.left.toOption.exists(_.exists(_.contains("ipcSockets"))), r)
  }

  test("valid pointer/focus/windowRules/agent/decorations/ipcSockets fixtures stay Right") {
    val json =
      """{"pointer":{"accelSpeed":0.5},"focus":{"indicator":"auto"},
        |"windowRules":[{"appIdPattern":"^foot$","workspace":2}],
        |"agent":{"command":["echo","hi"]},"decorations":"on",
        |"ipcSockets":{"swc.sock":"privileged"}}""".stripMargin
    assert(ConfigReload.parse(Right(json)).isRight, ConfigReload.parse(Right(json)))
  }

  // ── A key path no section reader asks for fails the reload too ─

  /** The `settings` tree `nix/modules/desktop-config.nix` generates with every option at its default
   *  (identical to `LiveSettingsSpec.DefaultTree`).
   */
  private val DefaultTree =
    """{"cursor":{"size":24,"theme":"Adwaita"},"decorations":"off",
      |"focus":{"borderPx":2,"colour":"#7f1d1d","indicator":"auto","shade":30},"gamma":1.0,
      |"idle":{"screenOffTimeoutSec":420,"timeoutSeconds":0},
      |"keyboard":{"repeat":{"delay":600,"rate":25},"xkb":{"layout":"us","options":"","variant":""}},
      |"layout":{"masterStack":{"count":1,"ratio":0.55}},"outputs":{},
      |"pointer":{"accelProfile":"adaptive","accelSpeed":0.0,"leftHanded":false,"naturalScroll":false},
      |"screenCycleOffSeconds":3,"startupScreenCycle":false,"terminal":"foot",
      |"touchpad":{"disableWhileTyping":true,"naturalScroll":true,"tapping":true},"windowRules":[]}""".stripMargin

  test("the full desktop-config.nix default tree: no section rejects it") {
    assert(ConfigReload.parse(Right(DefaultTree)).isRight, ConfigReload.parse(Right(DefaultTree)))
  }

  test("idle.timeoutSecond (a typo for timeoutSeconds) rejects the reload, naming the path") {
    val r = ConfigReload.parse(Right("""{"idle":{"timeoutSecond":5}}"""))
    assertEquals(r, Left(List("config: idle.timeoutSecond is not a known config key; ignored")))
  }

  test("a misspelt top-level key (gama) rejects the reload") {
    val r = ConfigReload.parse(Right("""{"gama":1.0}"""))
    assertEquals(r, Left(List("config: gama is not a known config key; ignored")))
  }

  test("outputs.X.scal (a typo for scale) rejects the reload, naming the path") {
    val r = ConfigReload.parse(Right("""{"outputs":{"eDP-1":{"scal":1.5}}}"""))
    assert(r.left.toOption.exists(_.exists(_.contains("outputs.eDP-1.scal"))), r)
  }

  test("windowRules[0].appid (a typo for appIdPattern) rejects the reload, naming the path") {
    val r = ConfigReload.parse(Right("""{"windowRules":[{"appid":"^foot$"}]}"""))
    assert(r.left.toOption.exists(_.exists(_.contains("windowRules[0].appid"))), r)
  }

  // ── What a reload commits ──────────────────────────────────────────

  private val m1080 = CommitLog.Mode(1920, 1080, 60000)
  private val m1440 = CommitLog.Mode(2560, 1440, 144000)
  private def cfg(t: Option[Transform]) = Some(OutputConfig.empty.copy(transform = t))

  test("transform: configured, else normal") {
    assertEquals(ConfigReload.transform(cfg(Some(Transform.Rot270))), Transform.Rot270)
    assertEquals(ConfigReload.transform(cfg(None)), Transform.Normal)
    assertEquals(ConfigReload.transform(None), Transform.Normal)
  }

  test("Transform.fromWlOutputTransform inverts wlOutputTransform") {
    Transform.values.foreach(t => assertEquals(Transform.fromWlOutputTransform(Transform.wlOutputTransform(t)), t))
    assertEquals(Transform.fromWlOutputTransform(42), Transform.Normal)
  }

  test("unchanged output: empty commit (no modeset)") {
    val c = ConfigReload.commit(Some(m1080), Transform.Normal, 1f, Some(m1080), None)
    assertEquals(c, Commit(None, None, None))
    assert(c.isEmpty)
  }

  test("new mode only") {
    assertEquals(ConfigReload.commit(Some(m1080), Transform.Normal, 1f, Some(m1440), None), Commit(Some(m1440), None, None))
  }

  test("new transform only") {
    assertEquals(ConfigReload.commit(Some(m1080), Transform.Normal, 1f, Some(m1080), cfg(Some(Transform.Rot90))),
      Commit(None, Some(Transform.Rot90), None))
  }

  test("a transform dropped from the file goes back to normal") {
    assertEquals(ConfigReload.commit(Some(m1080), Transform.Rot90, 1f, Some(m1080), cfg(None)),
      Commit(None, Some(Transform.Normal), None))
  }

  test("no mode list (headless): only the transform") {
    assertEquals(ConfigReload.commit(None, Transform.Normal, 1f, None, cfg(Some(Transform.Rot180))),
      Commit(None, Some(Transform.Rot180), None))
  }

  // ── Scale, and a mirror that stays restart-only ─────────────────────

  private def scaled(s: Option[Double]) = Some(OutputConfig.empty.copy(scale = s))
  private def mirroring(m: Option[String]) = Some(OutputConfig.empty.copy(mirror = m))

  test("scale differs: only the scale, no mode") {
    val c = ConfigReload.commit(Some(m1080), Transform.Normal, 1f, Some(m1080), scaled(Some(2.0)))
    assertEquals(c, Commit(None, None, Some(2.0)))
    assert(!c.isEmpty)
  }

  test("same scale: empty commit") {
    assert(ConfigReload.commit(Some(m1080), Transform.Normal, 2f, Some(m1080), scaled(Some(2.0))).isEmpty)
  }

  test("scale compares as Float: 1.1 is not a change against the float wlroots holds") {
    assert(ConfigReload.commit(None, Transform.Normal, 1.1f, None, scaled(Some(1.1))).isEmpty)
  }

  test("an entry dropped at scale 2.0 goes back to 1.0") {
    assertEquals(ConfigReload.commit(Some(m1080), Transform.Normal, 2f, Some(m1080), None),
      Commit(None, None, Some(1.0)))
  }

  test("an entry dropped at scale 1.0: empty commit") {
    assert(ConfigReload.commit(Some(m1080), Transform.Normal, 1f, Some(m1080), None).isEmpty)
  }

  // ── A power-on applies what a reload while off left ─────────────────

  test("power-on with a changed transform and scale carries both, no mode of its own") {
    val c = Some(OutputConfig.empty.copy(transform = Some(Transform.Rot90), scale = Some(2.0)))
    assertEquals(ConfigReload.powerOn(Transform.Normal, 1f, c), Commit(None, Some(Transform.Rot90), Some(2.0)))
  }

  test("power-on of an unchanged output carries neither") {
    val c = Some(OutputConfig.empty.copy(transform = Some(Transform.Rot90), scale = Some(1.1)))
    assert(ConfigReload.powerOn(Transform.Rot90, 1.1f, c).isEmpty)
    assert(ConfigReload.powerOn(Transform.Normal, 1f, None).isEmpty)
  }

  test("power-on after an entry was dropped while off undoes transform and scale") {
    assertEquals(ConfigReload.powerOn(Transform.Rot90, 2f, None), Commit(None, Some(Transform.Normal), Some(1.0)))
  }

  test("a mirror added or removed is a change; nothing else is") {
    assert(ConfigReload.mirrorChanged(running = false, mirroring(Some("DP-1"))))
    assert(ConfigReload.mirrorChanged(running = true, mirroring(None)))
    assert(ConfigReload.mirrorChanged(running = true, None))
    assert(!ConfigReload.mirrorChanged(running = true, mirroring(Some("DP-1"))))
    assert(!ConfigReload.mirrorChanged(running = false, mirroring(None)))
    assert(!ConfigReload.mirrorChanged(running = false, None))
  }

  test("log lines") {
    assertEquals(ConfigReload.failedLine("/etc/swc/config.json", List("a", "b")),
      "[compositor] reload-config: /etc/swc/config.json: a; b; running configuration kept")
    val Right(loaded) = ConfigReload.parse(Right(good)): @unchecked
    assertEquals(ConfigReload.appliedLine("/etc/swc/config.json", loaded),
      "[compositor] reload-config: /etc/swc/config.json: 2 output entries (DP-1, HDMI-A-1), start-up screen cycle on, off 5 s")
  }

  // The IPC reply carries the reload's outcome.
  private val Sys = "/etc/swc/config.json"
  private val Ov  = "/home/u/.config/swc/overrides.json"

  /** What `ConfigFile.reloadConfig` returns for `parseLayered`'s outcome, with `notApplied` from the devices. */
  private def replyOf(outcome: Either[(String, List[String]), (String, String, Loaded)], notApplied: List[String] = Nil) =
    ConfigReload.reply(outcome.map((label, _, _) => (label, notApplied)))

  test("reply: a layered file that applies is Ok") {
    val sys = ConfigOverrides.Read(Sys, Some(Right(good)))
    val ov  = ConfigOverrides.Read(Ov, None)
    assertEquals(replyOf(ConfigReload.parseLayered(sys, ov)), Ok)
  }

  // The file applied, the devices did not take all of it.
  test("reply: two apply-time failures are Err naming both, not a refused file") {
    val sys = ConfigOverrides.Read(Sys, Some(Right(good)))
    val ov  = ConfigOverrides.Read(Ov, Some(Right("""{"gamma":0.5}""")))
    val items = List(
      ConfigReload.keymapNotApplied(core.input.KeyboardConfig.default.copy(layout = "nonexistent")),
      ConfigReload.outputNotApplied("HDMI-A-1"))
    val Right((label, _, _)) = ConfigReload.parseLayered(sys, ov): @unchecked
    replyOf(ConfigReload.parseLayered(sys, ov), items) match
      case Err(message) =>
        assertEquals(message,
          s"$label: applied; not applied: keyboard layout 'nonexistent' variant ''; output HDMI-A-1 commit")
        assert(!message.contains("running configuration kept"), message)
      case other => fail(s"expected Err, got $other")
  }

  test("reply: a cursor theme that did not load is Err naming it") {
    val item = ConfigReload.cursorNotApplied(core.config.CursorConfig("nonexistent", 24))
    assertEquals(ConfigReload.reply(Right((Sys, List(item)))),
      Err(s"$Sys: applied; not applied: cursor theme 'nonexistent'"))
  }

  // What a reload runs without; each item's text, then the reply.
  private val mode1080 = Some(OutputConfig.empty.copy(mode = Some(OutputConfig.Mode(1920, 1080, 60000))))
  private val mode1234 = Some(OutputConfig.empty.copy(mode = Some(OutputConfig.Mode(1234, 567, 60000))))

  test("a mode the connector does not offer is an item; a listed mode or no mode is not") {
    val modes = List((1920, 1080, 59997), (1280, 720, 60000))
    assertEquals(ConfigReload.modeNotApplied("DP-1", modes, mode1234), Some("output DP-1 mode 1234x567@60 not offered"))
    assertEquals(ConfigReload.modeNotApplied("DP-1", modes, mode1080), None)
    assertEquals(ConfigReload.modeNotApplied("DP-1", modes, Some(OutputConfig.empty)), None)
    assertEquals(ConfigReload.modeNotApplied("DP-1", modes, None), None)
  }

  test("a headless output lists no modes: any configured mode is not offered") {
    assertEquals(ConfigReload.modeNotApplied("HEADLESS-1", Nil, mode1080), Some("output HEADLESS-1 mode 1920x1080@60 not offered"))
    assertEquals(ConfigReload.modeNotApplied("HEADLESS-1", Nil, None), None)
  }

  test("the restart items' text") {
    assertEquals(ConfigReload.ipcSocketsNotApplied, "ipcSockets (restart swc)")
    assertEquals(ConfigReload.agentuiCommandNotApplied, "agentui.command (restart swc)")
    assertEquals(ConfigReload.mirrorNotApplied("HDMI-A-1"), "output HDMI-A-1 mirror (restart swc)")
  }

  test("reply: a mode not offered and the restart items are Err naming each, not a refused file") {
    val items = List(ConfigReload.ipcSocketsNotApplied, ConfigReload.agentuiCommandNotApplied,
      ConfigReload.mirrorNotApplied("HDMI-A-1")) ++ ConfigReload.modeNotApplied("DP-1", Nil, mode1234).toList
    ConfigReload.reply(Right((Sys, items))) match
      case Err(message) =>
        assertEquals(message, s"$Sys: applied; not applied: ipcSockets (restart swc); agentui.command (restart swc); " +
          "output HDMI-A-1 mirror (restart swc); output DP-1 mode 1234x567@60 not offered")
        assert(!message.contains("running configuration kept"), message)
      case other => fail(s"expected Err, got $other")
  }

  // A `gamma` change that reached no output (LUT size 0).
  test("gammaNotApplied's text") {
    assertEquals(ConfigReload.gammaNotApplied("Virtual-1"), "output Virtual-1 gamma")
  }

  test("reply: a gamma failure is Err naming the output, not a refused file") {
    assertEquals(ConfigReload.reply(Right((Sys, List(ConfigReload.gammaNotApplied("Virtual-1"))))),
      Err(s"$Sys: applied; not applied: output Virtual-1 gamma"))
  }

  test("reply: a keymap failure and a gamma failure name both, gamma after the keymap") {
    val items = List(
      ConfigReload.keymapNotApplied(core.input.KeyboardConfig.default.copy(layout = "nonexistent")),
      ConfigReload.gammaNotApplied("Virtual-1"))
    ConfigReload.reply(Right((Sys, items))) match
      case Err(message) =>
        assertEquals(message, s"$Sys: applied; not applied: keyboard layout 'nonexistent' variant ''; output Virtual-1 gamma")
      case other => fail(s"expected Err, got $other")
  }

  // `gamma-set`/`gamma-reset`'s own reply (no file label).
  test("gammaSetReply: no failed output is Ok") {
    assertEquals(ConfigReload.gammaSetReply(Nil), Ok)
  }

  test("gammaSetReply: one failed output names it, no file label") {
    assertEquals(ConfigReload.gammaSetReply(List("Virtual-1")), Err("not applied: output Virtual-1 gamma"))
  }

  test("gammaSetReply: two failed outputs join with '; '") {
    assertEquals(ConfigReload.gammaSetReply(List("Virtual-1", "Virtual-2")),
      Err("not applied: output Virtual-1 gamma; output Virtual-2 gamma"))
  }

  test("reply: a rejected overrides file is Err naming it, the journal line's text") {
    val sys     = ConfigOverrides.Read(Sys, Some(Right(good)))
    val ov      = ConfigOverrides.Read(Ov, Some(Right("""{"gamma":"x"}""")))
    val outcome = ConfigReload.parseLayered(sys, ov)
    val Left((path, errors)) = outcome: @unchecked
    assertEquals(path, Ov)
    assertEquals(replyOf(outcome),
      Err(s"$Ov: config: gamma \"x\" is not a number; ignored; running configuration kept"))
    assertEquals(ConfigReload.failedLine(path, errors), s"[compositor] reload-config: ${ConfigReload.failure(path, errors)}")
  }

  test("reply: invalid JSON in the overrides file is Err naming it") {
    val sys = ConfigOverrides.Read(Sys, Some(Right(good)))
    val ov  = ConfigOverrides.Read(Ov, Some(Right("{not json")))
    replyOf(ConfigReload.parseLayered(sys, ov)) match
      case Err(message) => assert(message.startsWith(s"$Ov: "), message)
      case other        => fail(s"expected Err, got $other")
  }
