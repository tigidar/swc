package core.config

import munit.FunSuite

import core.config.ConfigOverrides.Read
import core.output.OutputConfig.Json

/** The agentica window's settings — defaults, parse, the allowlist overlay, the policy file, load. */
class AgentUiConfigSpec extends FunSuite:

  private val Pol = "/etc/swc/agentui.json"
  private val Ov  = "/home/u/.config/swc/overrides.json"

  private def pol(text: String) = Read(Pol, Some(Right(text)))
  private def ov(text: String)  = Read(Ov, Some(Right(text)))
  private val noPolicy          = Read(Pol, None)
  private val noOverrides       = Read(Ov, None)

  private def obj(fields: (String, Json)*): Json.Obj = Json.Obj(fields.toMap)
  private def num(n: Int)                  = Json.Num(BigDecimal(n))

  private val Default = AgentUiConfig.Default

  // ── defaults and parse ──────────────────────────────────────────────

  test("defaults: 16x32, 18 sidebar columns, wipe on lock, 2000 transcript lines"):
    assertEquals(Default, AgentUiConfig(AgentUiFont.Spleen16x32, 18, wipeOnLock = true, 2000))

  test("parse: every key"):
    val (c, w) = AgentUiConfig.parse(obj(
      "font" -> Json.Str("8x16"), "sidebarColumns" -> num(24), "wipeOnLock" -> Json.Bool(false), "transcriptLines" -> num(50)))
    assertEquals(c, AgentUiConfig(AgentUiFont.Spleen8x16, 24, wipeOnLock = false, 50))
    assertEquals(w, Nil)

  test("parse: each font name"):
    AgentUiFont.values.foreach { f =>
      assertEquals(AgentUiConfig.parse(obj("font" -> Json.Str(f.name)))._1.font, f)
    }

  test("parse: {} is the defaults"):
    assertEquals(AgentUiConfig.parse(obj()), (Default, Nil))

  test("parse: an unknown key is a warning, the rest is taken"):
    val (c, w) = AgentUiConfig.parse(obj("colour" -> Json.Str("red"), "sidebarColumns" -> num(10)))
    assertEquals(c, Default.copy(sidebarColumns = 10))
    assertEquals(w, List("colour is not an agentui key (font, sidebarColumns, wipeOnLock, transcriptLines); ignored"))

  test("parse: type errors and out-of-range values keep the default, one warning each"):
    val (c, w) = AgentUiConfig.parse(obj(
      "font" -> Json.Str("10x20"), "sidebarColumns" -> Json.Str("wide"), "wipeOnLock" -> Json.Str("yes"),
      "transcriptLines" -> num(0)))
    assertEquals(c, Default)
    assertEquals(w, List(
      "font \"10x20\" is not one of \"16x32\", \"8x16\", \"12x24\"; ignored",
      "sidebarColumns \"wide\" is not an integer in 0..120; ignored",
      "transcriptLines 0 is not an integer in 1..2000; ignored",
      "wipeOnLock \"yes\" is not true or false; ignored"))

  test("parse: a fractional or oversize integer is a type error"):
    assertEquals(AgentUiConfig.parse(obj("sidebarColumns" -> Json.Num(BigDecimal("12.5"))))._1, Default)
    assertEquals(AgentUiConfig.parse(obj("sidebarColumns" -> num(121)))._1, Default)
    assertEquals(AgentUiConfig.parse(obj("sidebarColumns" -> num(0)))._1.sidebarColumns, 0)

  test("parse: not an object → defaults with a warning"):
    assertEquals(AgentUiConfig.parse(Json.Arr(Nil)), (Default, List("agentui an array is not an object; defaults")))

  // ── overlay ─────────────────────────────────────────────────────────

  test("overlay: an allowed key replaces the default"):
    val (o, w) = AgentUiConfig.overlay(obj("font" -> Json.Str("16x32")), obj("font" -> Json.Str("8x16")), Set("font"), Ov)
    assertEquals(o, obj("font" -> Json.Str("8x16")))
    assertEquals(w, Nil)

  test("overlay: a locked key is dropped with a warning naming the key and the file"):
    val (o, w) = AgentUiConfig.overlay(obj("wipeOnLock" -> Json.Bool(true)),
      obj("wipeOnLock" -> Json.Bool(false), "font" -> Json.Str("8x16")), Set("font"), Ov)
    assertEquals(o, obj("wipeOnLock" -> Json.Bool(true), "font" -> Json.Str("8x16")))
    assertEquals(w, List(s"$Ov: agentui.wipeOnLock is not user-administrable (not in the overridable list); ignored"))

  test("overlay: an empty allowlist keeps the defaults whole"):
    val defaults = obj("font" -> Json.Str("16x32"), "sidebarColumns" -> num(30))
    val (o, w) = AgentUiConfig.overlay(defaults, obj("font" -> Json.Str("8x16"), "sidebarColumns" -> num(5)), Set.empty, Ov)
    assertEquals(o, defaults)
    assertEquals(w.size, 2)
    assert(w.forall(_.startsWith(s"$Ov: agentui.")), w)

  // ── policy file ─────────────────────────────────────────────────────

  test("policy: absent file → built-in defaults and all four keys overridable"):
    assertEquals(AgentUiConfig.policy(noPolicy), (AgentUiConfig.BuiltinPolicy, Nil))
    assertEquals(AgentUiConfig.BuiltinPolicy.overridable, Set("font", "sidebarColumns", "wipeOnLock", "transcriptLines"))

  test("policy: defaults and overridable as written"):
    val (p, w) = AgentUiConfig.policy(pol("""{"defaults":{"sidebarColumns":24},"overridable":["font"]}"""))
    assertEquals(p, AgentUiConfig.Policy(obj("sidebarColumns" -> num(24)), Set("font")))
    assertEquals(w, Nil)

  test("policy: overridable [] is the admin lock"):
    assertEquals(AgentUiConfig.policy(pol("""{"overridable":[]}"""))._1.overridable, Set.empty[String])

  test("policy: no overridable field → all keys; a non-array → none (fail closed)"):
    assertEquals(AgentUiConfig.policy(pol("""{"defaults":{}}"""))._1.overridable, AgentUiConfig.BuiltinPolicy.overridable)
    val (p, w) = AgentUiConfig.policy(pol("""{"overridable":"font"}"""))
    assertEquals(p.overridable, Set.empty[String])
    assertEquals(w, List(s"$Pol: overridable \"font\" is not an array; nothing is user-administrable"))

  test("policy: bad defaults, bad entries and unknown keys are warnings naming the file"):
    val (p, w) = AgentUiConfig.policy(pol(
      """{"defaults":{"font":"huge","sidebarColumns":30},"overridable":["font","colour",3],"extra":1}"""))
    assertEquals(p, AgentUiConfig.Policy(obj("sidebarColumns" -> num(30)), Set("font")))
    assertEquals(w, List(
      s"$Pol: extra is not a policy key (defaults, overridable); ignored",
      s"$Pol: defaults.font \"huge\" is not one of \"16x32\", \"8x16\", \"12x24\"; ignored",
      s"$Pol: overridable entry \"colour\" is not an agentui key; ignored",
      s"$Pol: overridable entry 3 is not an agentui key; ignored"))

  test("policy: invalid JSON → built-in policy with a warning"):
    val (p, w) = AgentUiConfig.policy(pol("{"))
    assertEquals(p, AgentUiConfig.BuiltinPolicy)
    assert(w.head.startsWith(s"$Pol: invalid JSON"), w)

  // ── load ────────────────────────────────────────────────────────────

  test("load: no files → defaults, no warning"):
    assertEquals(AgentUiConfig.load(noPolicy, noOverrides), AgentUiConfig.Loaded(Default, Nil))

  test("load: the user's font over the built-in policy"):
    val l = AgentUiConfig.load(noPolicy, ov("""{"keyboard":{},"strut":{},"agentui":{"font":"8x16"}}"""))
    assertEquals(l, AgentUiConfig.Loaded(Default.copy(font = AgentUiFont.Spleen8x16), Nil))

  test("load: admin default < user override < nothing locked"):
    val l = AgentUiConfig.load(
      pol("""{"defaults":{"sidebarColumns":24,"wipeOnLock":true},"overridable":["sidebarColumns","font"]}"""),
      ov("""{"agentui":{"sidebarColumns":12,"wipeOnLock":false}}"""))
    assertEquals(l.config, Default.copy(sidebarColumns = 12, wipeOnLock = true))
    assertEquals(l.warnings, List(s"$Ov: agentui.wipeOnLock is not user-administrable (not in the overridable list); ignored"))

  test("load: overridable [] ignores the user's font with the warning"):
    val l = AgentUiConfig.load(pol("""{"overridable":[]}"""), ov("""{"agentui":{"font":"8x16"}}"""))
    assertEquals(l.config, Default)
    assertEquals(l.warnings, List(s"$Ov: agentui.font is not user-administrable (not in the overridable list); ignored"))

  test("load: a type error in the user's section keeps the admin's default, not the built-in one"):
    val l = AgentUiConfig.load(pol("""{"defaults":{"sidebarColumns":30}}"""), ov("""{"agentui":{"sidebarColumns":"wide"}}"""))
    assertEquals(l.config.sidebarColumns, 30)
    assertEquals(l.warnings, List(s"$Ov: agentui.sidebarColumns \"wide\" is not an integer in 0..120; ignored"))

  test("load: an unknown key in the user's section is a warning naming the file"):
    val l = AgentUiConfig.load(noPolicy, ov("""{"agentui":{"theme":"dark"}}"""))
    assertEquals(l.config, Default)
    assertEquals(l.warnings, List(
      s"$Ov: agentui.theme is not an agentui key (font, sidebarColumns, wipeOnLock, transcriptLines); ignored"))

  test("load: a bad overrides file or section is one warning, the policy still applies"):
    val p = pol("""{"defaults":{"font":"8x16"}}""")
    val bad = AgentUiConfig.load(p, ov("{"))
    assertEquals(bad.config.font, AgentUiFont.Spleen8x16)
    assert(bad.warnings.size == 1 && bad.warnings.head.startsWith(s"$Ov: invalid JSON"), bad.warnings)
    assertEquals(bad.rejected, List(Ov))
    assertEquals(AgentUiConfig.load(p, ov("""{"agentui":3}""")).warnings, List(s"$Ov: agentui 3 is not an object; ignored"))
    val untrusted = AgentUiConfig.load(p, Read(Ov, Some(Left(s"$Ov is writable by group or others (mode 0664)"))))
    assertEquals(untrusted.warnings, List(s"$Ov is writable by group or others (mode 0664); ignored"))
    assertEquals(untrusted.config.font, AgentUiFont.Spleen8x16)
    assertEquals(untrusted.rejected, List(Ov))
    assertEquals(AgentUiConfig.load(pol("[]"), noOverrides).rejected, List(Pol))

  test("load: per-key problems reject no file"):
    assertEquals(AgentUiConfig.load(pol("""{"overridable":[]}"""), ov("""{"agentui":{"font":"x","theme":1}}""")).rejected, Nil)

  test("show: one line of the effective values"):
    assertEquals(AgentUiConfig.show(Default), "font 16x32, sidebarColumns 18, wipeOnLock true, transcriptLines 2000")
