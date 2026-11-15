package core.plugin

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class TierPolicySpec extends ScalaCheckSuite:

  /** The SDK Clock's imports, as `wasm-tools component wit` lists them (2026-10-21). */
  private val clockImports = List("strut:widget/host@0.1.0", "strut:widget/types@0.1.0")

  private val tiers = List(PluginTier.Pure, PluginTier.Readonly, PluginTier.Net)

  test("the Clock's imports pass every tier"):
    tiers.foreach(t => assertEquals(TierPolicy.check(t, clockImports), Nil, PluginTier.name(t)))

  test("a component with no imports passes pure"):
    assertEquals(TierPolicy.check(PluginTier.Pure, Nil), Nil)

  test("any wasi:* import fails pure"):
    TierPolicy.allowed(PluginTier.Net).filter(_.startsWith("wasi:")).foreach { w =>
      assertEquals(TierPolicy.check(PluginTier.Pure, clockImports :+ w), List(w))
    }
    assertEquals(TierPolicy.check(PluginTier.Pure, List("wasi:cli/environment@0.2.0")), List("wasi:cli/environment@0.2.0"))

  test("wasi:sockets/tcp fails readonly and passes net"):
    val imports = clockImports :+ "wasi:sockets/tcp@0.2.0"
    assertEquals(TierPolicy.check(PluginTier.Readonly, imports), List("wasi:sockets/tcp@0.2.0"))
    assertEquals(TierPolicy.check(PluginTier.Net, imports), Nil)

  test("readonly allows the filesystem and clocks, net does not allow wasi:cli"):
    assertEquals(TierPolicy.check(PluginTier.Readonly, List("wasi:filesystem/preopens@0.2.0", "wasi:clocks/wall-clock@0.2.0")), Nil)
    assertEquals(TierPolicy.check(PluginTier.Net, List("wasi:cli/environment@0.2.0")), List("wasi:cli/environment@0.2.0"))

  test("a different version of an allowed interface is a violation"):
    assertEquals(TierPolicy.check(PluginTier.Pure, List("strut:widget/host@0.3.0")), List("strut:widget/host@0.3.0"))

  /** The SDK Load's imports (`wasm-tools component wit`, 2026-10-21). */
  private val loadImports = List("strut:widget/procfs@0.2.0", "strut:widget/host@0.2.0", "strut:widget/types@0.2.0")

  test("procfs@0.2.0 fails pure and passes readonly and net; host/types@0.2.0 pass pure"):
    assertEquals(TierPolicy.check(PluginTier.Pure, loadImports), List("strut:widget/procfs@0.2.0"))
    assertEquals(TierPolicy.check(PluginTier.Readonly, loadImports), Nil)
    assertEquals(TierPolicy.check(PluginTier.Net, loadImports), Nil)

  test("there is no procfs@0.1.0"):
    assertEquals(TierPolicy.check(PluginTier.Net, List("strut:widget/procfs@0.1.0")), List("strut:widget/procfs@0.1.0"))

  test("allowed is strictly monotone: pure ⊂ readonly ⊂ net"):
    val p = TierPolicy.allowed(PluginTier.Pure)
    val r = TierPolicy.allowed(PluginTier.Readonly)
    val n = TierPolicy.allowed(PluginTier.Net)
    assert(p.subsetOf(r) && p != r)
    assert(r.subsetOf(n) && r != n)

  property("check returns exactly the imports outside allowed, each once, in input order"):
    val names = Gen.oneOf(TierPolicy.allowed(PluginTier.Net).toList ++ List("wasi:cli/stdout@0.2.0", "x:y/z@1.0.0"))
    forAll(Gen.listOf(names), Gen.oneOf(tiers)) { (imports, t) =>
      val bad = TierPolicy.check(t, imports)
      assertEquals(bad, imports.filterNot(TierPolicy.allowed(t).contains).distinct)
      assert(bad.forall(b => !TierPolicy.allowed(t).contains(b)))
    }

  property("a component passing a tier passes every wider tier"):
    forAll(Gen.listOf(Gen.oneOf(TierPolicy.allowed(PluginTier.Net).toList))) { imports =>
      if TierPolicy.check(PluginTier.Pure, imports).isEmpty then assertEquals(TierPolicy.check(PluginTier.Readonly, imports), Nil)
      if TierPolicy.check(PluginTier.Readonly, imports).isEmpty then assertEquals(TierPolicy.check(PluginTier.Net, imports), Nil)
    }
