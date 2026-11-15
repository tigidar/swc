package core.plugin

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class PluginCliSpec extends ScalaCheckSuite:

  test("a bare path is a pure plugin named after its basename without .wasm"):
    assertEquals(PluginCli.parse("/tmp/w/clock.wasm"), Right(PluginSpec("clock", "/tmp/w/clock.wasm")))

  test("a :tier suffix is split off when it names a tier"):
    assertEquals(PluginCli.parse("/p/thermal.wasm:readonly").map(s => (s.path, s.tier)), Right(("/p/thermal.wasm", PluginTier.Readonly)))
    assertEquals(PluginCli.parse("moon.wasm:net").map(_.tier), Right(PluginTier.Net))
    assertEquals(PluginCli.parse("moon.wasm:pure").map(_.tier), Right(PluginTier.Pure))

  test("a ':' that does not introduce a tier stays in the path"):
    assertEquals(PluginCli.parse("/a:b/clock.wasm").map(s => (s.name, s.path, s.tier)), Right(("clock", "/a:b/clock.wasm", PluginTier.Pure)))
    assertEquals(PluginCli.parse("/a:b/clock.wasm:net").map(s => (s.path, s.tier)), Right(("/a:b/clock.wasm", PluginTier.Net)))

  test("a basename that is not a plugin name is refused"):
    assert(PluginCli.parse("/tmp/Clock.wasm").isLeft)
    assert(PluginCli.parse("").isLeft)
    assert(PluginCli.parse("/tmp/").isLeft)

  test("merge: a CLI entry replaces the config entry of the same name in place, new ones follow"):
    val a = PluginSpec("a", "/c/a.wasm", recycleAfter = 3)
    val b = PluginSpec("b", "/c/b.wasm")
    val b2 = PluginSpec("b", "/cli/b.wasm")
    val c = PluginSpec("c", "/cli/c.wasm")
    assertEquals(PluginCli.merge(List(a, b), List(c, b2)), List(a, b2, c))
    assertEquals(PluginCli.merge(Nil, List(c, c)), List(c))
    assertEquals(PluginCli.merge(Nil, List(c, c.copy(path = "/later/c.wasm"))), List(c.copy(path = "/later/c.wasm")))

  property("merge keeps names unique and every CLI entry wins"):
    val spec = for
      n <- Gen.oneOf("a", "b", "c", "d")
      p <- Gen.oneOf("/x", "/y")
    yield PluginSpec(n, p)
    forAll(Gen.listOf(spec).map(_.distinctBy(_.name)), Gen.listOf(spec)) { (config, cli) =>
      val m = PluginCli.merge(config, cli)
      val lastCli = cli.map(s => s.name -> s).toMap
      m.map(_.name).distinct == m.map(_.name) &&
        lastCli.forall((n, s) => m.find(_.name == n).contains(s)) &&
        config.filterNot(c => lastCli.contains(c.name)).forall(m.contains)
    }

  test("~ expands to $HOME only as the leading path element"):
    assertEquals(PluginCli.expandHome("~/w/clock.wasm", Some("/home/u")), "/home/u/w/clock.wasm")
    assertEquals(PluginCli.expandHome("~", Some("/home/u")), "/home/u")
    assertEquals(PluginCli.expandHome("/x/~/y", Some("/home/u")), "/x/~/y")
    assertEquals(PluginCli.expandHome("~bob/x", Some("/home/u")), "~bob/x")
    assertEquals(PluginCli.expandHome("~/x", None), "~/x")

  test("poll-interval-ms over an hour is clamped with a warning"):
    assertEquals(PluginCli.clampInterval("p", 1000), (1000L, None))
    assertEquals(PluginCli.clampInterval("p", 3600000), (3600000L, None))
    val (v, w) = PluginCli.clampInterval("p", 4294967295L)
    assertEquals(v, 3600000L)
    assert(w.exists(_.contains("clamped")))

  private val thermalImports = List("strut:widget/types@0.1.0", "wasi:filesystem/types@0.2.0", "wasi:filesystem/preopens@0.2.0")
  private val rt = Some("/run/user/1000")

  test("admit: a readonly component on the readonly tier with a sysfs grant"):
    val spec = PluginSpec("thermal", "/t.wasm", PluginTier.Readonly, List(Preopen("/sys", "/sys")))
    assertEquals(PluginCli.admit(spec, thermalImports, rt, None), Right(Nil))

  test("admit: the same component on the pure tier is a tier violation naming the imports"):
    val spec = PluginSpec("thermal", "/t.wasm", PluginTier.Pure)
    assertEquals(PluginCli.admit(spec, thermalImports, rt, None),
      Left("tier pure violation: wasi:filesystem/types@0.2.0 wasi:filesystem/preopens@0.2.0"))

  test("admit: a grant of the runtime dir is refused, never dropped"):
    val spec = PluginSpec("thermal", "/t.wasm", PluginTier.Readonly, List(Preopen("/sys", "/sys"), Preopen("/run/user/1000", "/r")))
    assertEquals(PluginCli.admit(spec, thermalImports, rt, None), Left("preopen refused: /run/user/1000: is $XDG_RUNTIME_DIR"))

  test("admit: a grant of $HOME is refused; a pure plugin's grants are not judged"):
    val spec = PluginSpec("thermal", "/t.wasm", PluginTier.Net, List(Preopen("/home/ana", "/h")))
    assertEquals(PluginCli.admit(spec, thermalImports, rt, Some("/home/ana")), Left("preopen refused: /home/ana: is $HOME"))
    assertEquals(PluginCli.admit(PluginSpec("p", "/p.wasm", PluginTier.Pure, List(Preopen("/run", "/run"))), Nil, rt, None), Right(Nil))
