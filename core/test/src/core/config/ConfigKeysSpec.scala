package core.config

import munit.FunSuite

/** The one table of every known config key path. */
class ConfigKeysSpec extends FunSuite:

  /** The `settings` tree `nix/modules/desktop-config.nix` generates with every option at its default
   *  (identical to `LiveSettingsSpec.DefaultTree`: every key in it is known).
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

  test("the full desktop-config.nix default tree: no unknown keys"):
    assertEquals(ConfigKeys.unknown(DefaultTree), Nil)

  test("every Overridable/SystemOnly section's valid keys: no unknown keys"):
    val json =
      """{"outputs":{"DP-1":{"mode":"1920x1080@60","scale":1.5,"transform":"90",
        |"position":{"x":0,"y":0},"mirror":"HDMI-A-1"}},
        |"keyboard":{"xkb":{"layout":"us","variant":"","options":""},"repeat":{"rate":25,"delay":600}},
        |"pointer":{"naturalScroll":false,"leftHanded":false,"accelProfile":"adaptive","accelSpeed":0.0},
        |"touchpad":{"naturalScroll":true,"tapping":true,"disableWhileTyping":true},
        |"cursor":{"theme":"Adwaita","size":24},
        |"idle":{"timeoutSeconds":0,"screenOffTimeoutSec":420},
        |"gamma":1.0,"layout":{"masterStack":{"ratio":0.55,"count":1}},"terminal":"foot",
        |"startupScreenCycle":false,"screenCycleOffSeconds":3,"decorations":"off",
        |"focus":{"indicator":"auto","borderPx":2,"shade":30,"colour":"#7f1d1d"},
        |"windowRules":[{"appIdPattern":"^foot$","output":"DP-1","workspace":2,
        |"floating":false,"follow":true,"decorations":"server"}],
        |"ipcSockets":{"swc.sock":"privileged"},
        |"agent":{"command":["echo","hi"],"socket":null,"env":{"K":"V"},"wipeCommand":["rm"]}}""".stripMargin
    assertEquals(ConfigKeys.unknown(json), Nil)

  test("a misspelt nested key: one warning naming the path"):
    assertEquals(ConfigKeys.unknown("""{"idle":{"timeoutSecond":5}}"""),
      List("config: idle.timeoutSecond is not a known config key; ignored"))

  test("a misspelt top-level key: one warning naming it"):
    assertEquals(ConfigKeys.unknown("""{"gama":1.0}"""),
      List("config: gama is not a known config key; ignored"))

  test("a misspelt field inside an outputs entry: one warning naming the output and path"):
    assertEquals(ConfigKeys.unknown("""{"outputs":{"eDP-1":{"scal":1.5}}}"""),
      List("config: outputs.eDP-1.scal is not a known config key; ignored"))

  test("a misspelt field inside a windowRules entry: one warning naming the index and path"):
    assertEquals(ConfigKeys.unknown("""{"windowRules":[{"appid":"^foot$"}]}"""),
      List("config: windowRules[0].appid is not a known config key; ignored"))

  test("strut and agentui contents are never descended into"):
    assertEquals(ConfigKeys.unknown("""{"strut":{"anything":"goes","nested":{"too":1}},"agentui":{"font":"16x32"}}"""), Nil)

  test("wrong shape at a path is left to that section's own reader, not duplicated here"):
    assertEquals(ConfigKeys.unknown("""{"idle":3,"outputs":"nope","windowRules":{}}"""), Nil)

  test("invalid JSON or a non-object top level: no warning, every other reader's job"):
    assertEquals(ConfigKeys.unknown("{oops"), Nil)
    assertEquals(ConfigKeys.unknown("[]"), Nil)

  test("multiple unknown paths: one warning each, sorted"):
    assertEquals(ConfigKeys.unknown("""{"gama":1,"idle":{"timeoutSecond":5}}"""), List(
      "config: gama is not a known config key; ignored",
      "config: idle.timeoutSecond is not a known config key; ignored"))
