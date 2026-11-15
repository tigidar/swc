package core.panel

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.plugin.{PluginSpec, PluginTier, Preopen, ProcFile}

class PolicySpec extends ScalaCheckSuite:

  private val path = "/etc/strut/policy.json"

  // ── capPlugins ──────────────────────────────────────────────────────

  test("NoCap keeps every grant (today's behaviour, no policy file)"):
    val spec = PluginSpec("p", "/p.wasm", PluginTier.Readonly, List(Preopen("/mnt/data", "/mnt/data")))
    val (kept, warnings) = Policy.capPlugins(Policy.NoCap, List(spec), path)
    assertEquals(kept, List(spec))
    assertEquals(warnings, Nil)

  test("Default (an empty but present policy file): only the measured-safe set survives"):
    val spec = PluginSpec("p", "/p.wasm", PluginTier.Readonly, List(Preopen("/mnt/data", "/mnt/data"), Preopen("/sys", "/sys")))
    val (kept, warnings) = Policy.capPlugins(Policy.Default, List(spec), path)
    assertEquals(kept, List(spec.copy(preopen = List(Preopen("/sys", "/sys")))))
    assertEquals(warnings, List(s"$path: plugins[p]: preopen /mnt/data outside the policy cap; dropped"))

  test("a sub-path of an allowed root is kept"):
    val spec = PluginSpec("p", "/p.wasm", PluginTier.Readonly, List(Preopen("/sys/class/thermal", "/g")))
    val (kept, warnings) = Policy.capPlugins(Policy.Default, List(spec), path)
    assertEquals(kept, List(spec))
    assertEquals(warnings, Nil)

  test("plugins.enabled=false drops every plugin, one warning"):
    val specs = List(PluginSpec("a", "/a.wasm"), PluginSpec("b", "/b.wasm"))
    val policy = Policy.Default.copy(pluginsAllow = false)
    val (kept, warnings) = Policy.capPlugins(policy, specs, path)
    assertEquals(kept, Nil)
    assertEquals(warnings, List(s"$path: plugins disabled by policy; 2 plugin(s) skipped"))

  test("plugins.enabled=false on an empty list: no warning"):
    assertEquals(Policy.capPlugins(Policy.Default.copy(pluginsAllow = false), Nil, path), (Nil, Nil))

  test("network needs both: a net-tier plugin is dropped when the policy refuses network"):
    val spec = PluginSpec("p", "/p.wasm", PluginTier.Net)
    val (kept, warnings) = Policy.capPlugins(Policy.Default.copy(networkAllow = false), List(spec), path)
    assertEquals(kept, Nil)
    assertEquals(warnings, List(s"$path: plugins[p]: network capability capped by policy; skipped"))

  test("network allowed: a net-tier plugin survives untouched"):
    val spec = PluginSpec("p", "/p.wasm", PluginTier.Net)
    assertEquals(Policy.capPlugins(Policy.Default, List(spec), path), (List(spec), Nil))

  // ── capWidgets ──────────────────────────────────────────────────────

  test("a widget kind outside the cap is skipped with a warning; a disabled entry outside it is silent"):
    val widgets = List(WidgetEntry(WidgetKind.Cpu), WidgetEntry(WidgetKind.Memory, enabled = false))
    val policy = Policy.Default.copy(widgetKindsAllow = Some(Set(WidgetKind.Memory)))
    val (allowed, warnings) = Policy.capWidgets(policy, widgets, path)
    assertEquals(allowed, Set(WidgetKind.Memory))
    assertEquals(warnings, List(s"$path: widgets[cpu]: outside the policy cap; skipped"))

  test("widgetKindsAllow absent: every kind is allowed"):
    val (allowed, warnings) = Policy.capWidgets(Policy.Default, List(WidgetEntry(WidgetKind.Cpu)), path)
    assertEquals(allowed, WidgetKind.values.toSet)
    assertEquals(warnings, Nil)

  // ── apply (composition) ─────────────────────────────────────────────

  test("apply composes capPlugins and capWidgets, and forwards procfsAllow unchanged"):
    val user = StrutConfig.Default.copy(
      plugins = List(PluginSpec("p", "/p.wasm", PluginTier.Readonly, List(Preopen("/sys", "/sys"), Preopen("/opt", "/opt")))),
      widgets = List(WidgetEntry(WidgetKind.Cpu), WidgetEntry(WidgetKind.Clock))
    )
    val policy = Policy.Default.copy(widgetKindsAllow = Some(Set(WidgetKind.Clock)))
    val (effective, warnings) = Policy.apply(policy, user, path)
    assertEquals(effective.plugins, List(PluginSpec("p", "/p.wasm", PluginTier.Readonly, List(Preopen("/sys", "/sys")))))
    assertEquals(effective.widgetKinds, Set(WidgetKind.Clock))
    assertEquals(effective.procfsAllow, policy.procfsAllow)
    assertEquals(warnings, List(
      s"$path: plugins[p]: preopen /opt outside the policy cap; dropped",
      s"$path: widgets[cpu]: outside the policy cap; skipped"
    ))

  // ── parse ────────────────────────────────────────────────────────────

  test("the AC's own worked example"):
    val json = """{"plugins":{"enabled":true,"preopen":["/sys","/proc/pressure"],"procfs":["stat","meminfo"],"network":false},"widgets":["cpu","memory"]}"""
    val (policy, warnings) = Policy.parse(json)
    assertEquals(policy, Policy(List("/sys", "/proc/pressure"), Set(ProcFile.Stat, ProcFile.Meminfo), false,
      Some(Set(WidgetKind.Cpu, WidgetKind.Memory)), true))
    assertEquals(warnings, Nil)

  test("absent plugins/widgets keys: the schema's own per-key defaults"):
    assertEquals(Policy.parse("{}"), (Policy.Default, Nil))

  test("unknown top-level key: one warning, defaults"):
    val (policy, warnings) = Policy.parse("""{"colour":"blue"}""")
    assertEquals(policy, Policy.Default)
    assertEquals(warnings, List("unknown key 'colour'"))

  test("plugins not an object: defaults, one warning"):
    val (policy, warnings) = Policy.parse("""{"plugins":[]}""")
    assertEquals(policy, Policy.Default)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("plugins"), warnings)

  test("invalid JSON: Default, one warning"):
    for bad <- List("", "{", "not json", "[1,2]") do
      val (policy, warnings) = Policy.parse(bad)
      assertEquals(policy, Policy.Default, bad)
      assertEquals(warnings.size, 1, bad)

  test("non-object top level: Default, one warning"):
    assertEquals(Policy.parse("42"), (Policy.Default, List("top level is not an object; using defaults")))

  test("an unknown procfs/widget name is skipped with a warning, the rest survive"):
    val (policy, warnings) = Policy.parse("""{"plugins":{"procfs":["stat","bogus"]},"widgets":["cpu","bogus"]}""")
    assertEquals(policy.procfsAllow, Set(ProcFile.Stat))
    assertEquals(policy.widgetKindsAllow, Some(Set(WidgetKind.Cpu)))
    assertEquals(warnings, List("plugins.procfs: unknown file 'bogus', skipped", "widgets: unknown kind 'bogus', skipped"))

  property("parse never throws on arbitrary strings"):
    forAll: (s: String) =>
      Policy.parse(s)
      true

  // ── properties: effective ⊆ user and effective ⊆ policy; idempotent ──

  private val genPreopenPath: Gen[String] =
    Gen.oneOf("/sys", "/sys/class/thermal", "/proc/pressure", "/opt/plugin", "/mnt/data", "/proc/asound")

  private val genPreopen: Gen[Preopen] = genPreopenPath.map(p => Preopen(p, p))

  private val genPolicy: Gen[Policy] =
    for
      preopenAllow     <- Gen.choose(0, 3).flatMap(n => Gen.listOfN(n, Gen.oneOf("/sys", "/proc/pressure", "/opt")))
      procfsAllow      <- Gen.someOf(ProcFile.values.toSeq).map(_.toSet)
      networkAllow     <- Gen.oneOf(true, false)
      widgetKindsAllow <- Gen.option(Gen.someOf(WidgetKind.values.toSeq).map(_.toSet))
      pluginsAllow     <- Gen.oneOf(true, false)
    yield Policy(preopenAllow, procfsAllow, networkAllow, widgetKindsAllow, pluginsAllow)

  /** Index-based names, so a kept entry maps back to its own ask unambiguously. */
  private val genPluginSpecs: Gen[List[PluginSpec]] =
    val body = for
      tier         <- Gen.oneOf(PluginTier.values.toSeq)
      preopenCount <- if tier == PluginTier.Pure then Gen.const(0) else Gen.choose(0, 3)
      preopen      <- Gen.listOfN(preopenCount, genPreopen)
    yield (tier, preopen)
    Gen.choose(0, 5).flatMap(n => Gen.listOfN(n, body)).map { bodies =>
      bodies.zipWithIndex.map { case ((tier, pre), i) => PluginSpec(s"p$i", s"/p$i.wasm", tier, pre) }
    }

  private val genWidgetEntry: Gen[WidgetEntry] =
    for
      kind    <- Gen.oneOf(WidgetKind.values.toSeq)
      enabled <- Gen.oneOf(true, false)
    yield WidgetEntry(kind, enabled)

  property("capPlugins: every surviving plugin's preopen is a subset of its own ask and of the policy's cap"):
    forAll(genPolicy, genPluginSpecs): (policy, specs) =>
      val (kept, _) = Policy.capPlugins(policy, specs, path)
      val byName = specs.map(s => s.name -> s).toMap
      kept.length <= specs.length &&
        kept.forall { k =>
          k.preopen.toSet.subsetOf(byName(k.name).preopen.toSet) &&
            k.preopen.forall(p => Policy.underCap(policy.preopenAllow, p.host))
        }

  property("capWidgets: the allowed set is a subset of the policy's own cap (or every kind, when absent)"):
    forAll(genPolicy, Gen.listOf(genWidgetEntry)): (policy, widgets) =>
      val (allowed, _) = Policy.capWidgets(policy, widgets, path)
      allowed.subsetOf(policy.widgetKindsAllow.getOrElse(WidgetKind.values.toSet))

  property("apply is idempotent: re-applying over the already-capped result changes nothing"):
    forAll(genPolicy, genPluginSpecs, Gen.listOf(genWidgetEntry)): (policy, plugins, widgets) =>
      val user1 = StrutConfig.Default.copy(plugins = plugins, widgets = widgets)
      val (effective1, _) = Policy.apply(policy, user1, path)
      val user2 = user1.copy(plugins = effective1.plugins, widgets = widgets.filter(e => effective1.widgetKinds.contains(e.kind)))
      val (effective2, warnings2) = Policy.apply(policy, user2, path)
      effective2.plugins == effective1.plugins && effective2.widgetKinds == effective1.widgetKinds && warnings2.isEmpty
