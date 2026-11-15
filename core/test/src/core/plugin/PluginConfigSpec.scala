package core.plugin

import munit.FunSuite

import core.output.OutputConfig.Json

class PluginConfigSpec extends FunSuite:

  private def obj(fields: (String, Json)*): Json = Json.Obj(fields.toMap)

  test("a minimal valid entry: defaults for tier, preopen, budget_ms, recycle_after"):
    val (specs, warnings) = PluginConfig.parse(List(obj("name" -> Json.Str("moon"), "path" -> Json.Str("/p/moon.wasm"))))
    assertEquals(warnings, Nil)
    assertEquals(specs, List(PluginSpec("moon", "/p/moon.wasm")))

  test("tier, preopen, budget_ms, recycle_after all read"):
    val (specs, warnings) = PluginConfig.parse(List(obj(
      "name" -> Json.Str("temp"), "path" -> Json.Str("/p/temp.wasm"), "tier" -> Json.Str("readonly"),
      "preopen" -> Json.Arr(List(Json.Str("/sys"), obj("host" -> Json.Str("/a"), "guest" -> Json.Str("/b")))),
      "budget_ms" -> Json.Num(BigDecimal(100)), "recycle_after" -> Json.Num(BigDecimal(10))
    )))
    assertEquals(warnings, Nil)
    assertEquals(specs, List(PluginSpec("temp", "/p/temp.wasm", PluginTier.Readonly,
      List(Preopen("/sys", "/sys"), Preopen("/a", "/b")), 100, 10)))

  test("a readonly entry with no preopen key gets the readonly default"):
    val (specs, warnings) = PluginConfig.parse(List(obj(
      "name" -> Json.Str("temp"), "path" -> Json.Str("/p/temp.wasm"), "tier" -> Json.Str("readonly")
    )))
    assertEquals(warnings, Nil)
    assertEquals(specs, List(PluginSpec("temp", "/p/temp.wasm", PluginTier.Readonly, PreopenPolicy.ReadonlyDefault)))

  test("a net entry with no preopen key also gets the readonly default"):
    val (specs, warnings) = PluginConfig.parse(List(obj(
      "name" -> Json.Str("temp"), "path" -> Json.Str("/p/temp.wasm"), "tier" -> Json.Str("net")
    )))
    assertEquals(warnings, Nil)
    assertEquals(specs, List(PluginSpec("temp", "/p/temp.wasm", PluginTier.Net, PreopenPolicy.ReadonlyDefault)))

  test("an explicit empty preopen array on a readonly entry opts out of the default"):
    val (specs, warnings) = PluginConfig.parse(List(obj(
      "name" -> Json.Str("temp"), "path" -> Json.Str("/p/temp.wasm"), "tier" -> Json.Str("readonly"),
      "preopen" -> Json.Arr(Nil)
    )))
    assertEquals(warnings, Nil)
    assertEquals(specs, List(PluginSpec("temp", "/p/temp.wasm", PluginTier.Readonly, Nil)))

  test("a pure entry with no preopen key is not defaulted"):
    val (specs, warnings) = PluginConfig.parse(List(obj("name" -> Json.Str("a"), "path" -> Json.Str("/p"))))
    assertEquals(warnings, Nil)
    assertEquals(specs, List(PluginSpec("a", "/p", PluginTier.Pure, Nil)))

  test("name must match [a-z0-9-]{1,32}: bad name drops the entry, one warning"):
    val (specs, warnings) = PluginConfig.parse(List(obj("name" -> Json.Str("Moon!"), "path" -> Json.Str("/p"))))
    assertEquals(specs, Nil)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("name"), warnings)

  test("duplicate name keeps the first, one warning, other entries survive"):
    val (specs, warnings) = PluginConfig.parse(List(
      obj("name" -> Json.Str("a"), "path" -> Json.Str("/p1")),
      obj("name" -> Json.Str("b"), "path" -> Json.Str("/p2")),
      obj("name" -> Json.Str("a"), "path" -> Json.Str("/p3"))
    ))
    assertEquals(specs, List(PluginSpec("a", "/p1"), PluginSpec("b", "/p2")))
    assertEquals(warnings, List("plugins: duplicate name 'a', keeping the first"))

  test("empty path drops the entry, one warning"):
    val (specs, warnings) = PluginConfig.parse(List(obj("name" -> Json.Str("a"), "path" -> Json.Str(""))))
    assertEquals(specs, Nil)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("path"), warnings)

  test("bad tier drops the entry, one warning"):
    val (specs, warnings) = PluginConfig.parse(List(obj("name" -> Json.Str("a"), "path" -> Json.Str("/p"), "tier" -> Json.Str("admin"))))
    assertEquals(specs, Nil)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("tier"), warnings)

  test("budget_ms out of 1..1000 drops the entry, one warning"):
    for bad <- List(Json.Num(BigDecimal(0)), Json.Num(BigDecimal(1001)), Json.Str("50")) do
      val (specs, warnings) = PluginConfig.parse(List(obj("name" -> Json.Str("a"), "path" -> Json.Str("/p"), "budget_ms" -> bad)))
      assertEquals(specs, Nil, bad.toString)
      assertEquals(warnings.size, 1, bad.toString)

  test("recycle_after < 0 drops the entry, one warning"):
    val (specs, warnings) = PluginConfig.parse(List(obj("name" -> Json.Str("a"), "path" -> Json.Str("/p"), "recycle_after" -> Json.Num(BigDecimal(-1)))))
    assertEquals(specs, Nil)
    assertEquals(warnings.size, 1)

  test("preopen path not absolute drops the entry, one warning"):
    val (specs, warnings) = PluginConfig.parse(List(obj(
      "name" -> Json.Str("a"), "path" -> Json.Str("/p"), "tier" -> Json.Str("readonly"),
      "preopen" -> Json.Arr(List(Json.Str("relative/path")))
    )))
    assertEquals(specs, Nil)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("absolute"), warnings)

  test("preopen on a pure plugin: one warning, ignored (entry otherwise survives)"):
    val (specs, warnings) = PluginConfig.parse(List(obj(
      "name" -> Json.Str("a"), "path" -> Json.Str("/p"), "preopen" -> Json.Arr(List(Json.Str("/sys")))
    )))
    assertEquals(specs, List(PluginSpec("a", "/p", PluginTier.Pure, Nil)))
    assertEquals(warnings, List("plugins[0]: preopen ignored on a pure plugin"))

  test("unknown key in an entry: one warning, entry otherwise parses"):
    val (specs, warnings) = PluginConfig.parse(List(obj("name" -> Json.Str("a"), "path" -> Json.Str("/p"), "colour" -> Json.Str("blue"))))
    assertEquals(specs, List(PluginSpec("a", "/p")))
    assertEquals(warnings, List("unknown key 'plugins[0].colour'"))

  test("a non-object entry: dropped, one warning, other entries survive"):
    val (specs, warnings) = PluginConfig.parse(List(
      Json.Str("not an object"),
      obj("name" -> Json.Str("a"), "path" -> Json.Str("/p"))
    ))
    assertEquals(specs, List(PluginSpec("a", "/p")))
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("plugins[0]"), warnings)

  test("render is the inverse of parse for a full entry"):
    val spec = PluginSpec("temp", "/p/temp.wasm", PluginTier.Net, List(Preopen("/sys", "/sys"), Preopen("/a", "/b")), 200, 7200)
    val (specs, warnings) = PluginConfig.parse(List(PluginConfig.render(spec)))
    assertEquals(warnings, Nil)
    assertEquals(specs, List(spec))

class PluginConfigAlignSpec extends munit.FunSuite:
  import core.output.OutputConfig.Json
  import core.widget.Align

  private def entry(extra: (String, Json)*): Json =
    Json.Obj(Map("name" -> Json.Str("clock"), "path" -> Json.Str("/x/clock.wasm")) ++ extra)

  test("align defaults to end and parses start|center|end"):
    assertEquals(PluginConfig.parse(List(entry()))._1.map(_.align), List(Align.End))
    assertEquals(PluginConfig.parse(List(entry("align" -> Json.Str("start"))))._1.map(_.align), List(Align.Start))
    assertEquals(PluginConfig.parse(List(entry("align" -> Json.Str("center"))))._1.map(_.align), List(Align.Center))

  test("a bad align drops the entry with a warning"):
    val (specs, warnings) = PluginConfig.parse(List(entry("align" -> Json.Str("left"))))
    assertEquals(specs, Nil)
    assert(warnings.exists(_.contains("align")), warnings)
