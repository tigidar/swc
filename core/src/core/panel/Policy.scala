package core.panel

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json
import core.plugin.{PluginSpec, PluginTier, Preopen, PreopenPolicy, ProcFile}

/**
 * The administrator's cap, `/etc/strut/policy.json`
 * (`$STRUT_POLICY` overrides for tests), read before the user config
 * (`StrutConfig`). The popup never writes it;
 * strut itself never writes it either. Two different "defaults" matter and
 * must not be confused: a *present* policy file that omits a key falls back
 * to [[Policy.Default]] for that key (the measured-safe preopen set —
 * writing any policy file at all opts into that baseline); a policy file
 * that does not exist at all is [[Policy.NoCap]] instead (every field fully
 * permissive — "Files" AC's "absent policy = no cap", today's behaviour).
 */
final case class Policy(
  preopenAllow:     List[String]              = Policy.SafePreopenAllow,
  procfsAllow:      Set[ProcFile]             = ProcFile.values.toSet,
  networkAllow:     Boolean                   = true,
  widgetKindsAllow: Option[Set[WidgetKind]]   = None,
  pluginsAllow:     Boolean                   = true
)

/**
 * What a user's ask ([[StrutConfig]]) reduces to after [[Policy.apply]]'s
 * admin cap — the only things the rest of strut should read once a policy
 * is in play (AC "Where it bites"). `widgetKinds` is the *allowed* set, not
 * the user's own choice within it — [[WidgetConfig.slots]] still filters
 * `StrutConfig.widgets` by `enabled`, and now also by membership here.
 */
final case class Effective(
  plugins:     List[PluginSpec],
  widgetKinds: Set[WidgetKind],
  procfsAllow: Set[ProcFile]
)

object Policy:

  val DefaultPath: String = "/etc/strut/policy.json"

  /** The measured-safe set, by host path — the schema's per-key default, not [[NoCap]]'s. */
  val SafePreopenAllow: List[String] = PreopenPolicy.ReadonlyDefault.map(_.host)

  /** The schema's own per-key defaults ([[parse]]'s fallback when a *present* policy file omits that key). */
  val Default: Policy = Policy()

  /**
   * No `/etc/strut/policy.json` at all: no cap whatsoever, not [[Default]]'s
   * own safe preopen baseline — the "Files" AC's "absent policy = no cap".
   * `"/"` as the sole preopen root matches every absolute host path through
   * [[underCap]]'s prefix check; [[PreopenPolicy]]'s own deny-list is the
   * real gate on what a grant may name.
   */
  val NoCap: Policy = Default.copy(preopenAllow = List("/"))

  private val KnownTopKeys = Set("plugins", "widgets")
  private val KnownPluginsKeys = Set("enabled", "preopen", "procfs", "network")

  /**
   * Same shape as `StrutConfig.parse`: an invalid field keeps that field's
   * default and adds one warning naming the key and the bad value; an
   * unrecognised key adds one `unknown key` warning; invalid JSON or a
   * non-object top level gives [[Default]] and one warning. Never throws.
   */
  def parse(json: String): (Policy, List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          val warnings = List.newBuilder[String]

          val (pluginsAllow, preopenAllow, procfsAllow, networkAllow, pluginsWarnings) =
            top.get("plugins") match
              case None | Some(Json.Null) =>
                (Default.pluginsAllow, Default.preopenAllow, Default.procfsAllow, Default.networkAllow, Nil)
              case Some(Json.Obj(fs)) => parsePlugins(fs)
              case Some(j) =>
                (Default.pluginsAllow, Default.preopenAllow, Default.procfsAllow, Default.networkAllow,
                  List(s"plugins ${Json.show(j)} is not an object; using defaults"))
          warnings ++= pluginsWarnings

          val (widgetKindsAllow, widgetsWarnings) = top.get("widgets") match
            case None | Some(Json.Null) => (Default.widgetKindsAllow, Nil)
            case Some(Json.Arr(items))  => parseWidgetKinds(items)
            case Some(j)                => (Default.widgetKindsAllow, List(s"widgets ${Json.show(j)} is not an array; using defaults"))
          warnings ++= widgetsWarnings

          top.keys.foreach(k => if !KnownTopKeys.contains(k) then warnings += s"unknown key '$k'")

          (Policy(preopenAllow, procfsAllow, networkAllow, widgetKindsAllow, pluginsAllow), warnings.result())
        case _ => (Default, List("top level is not an object; using defaults"))
    catch case NonFatal(e) => (Default, List(s"invalid JSON (${e.getMessage}); using defaults"))

  private def parsePlugins(fs: Map[String, Json]): (Boolean, List[String], Set[ProcFile], Boolean, List[String]) =
    val warnings = List.newBuilder[String]
    fs.keys.foreach(k => if !KnownPluginsKeys.contains(k) then warnings += s"unknown key 'plugins.$k'")

    val enabled = fs.get("enabled") match
      case None               => Default.pluginsAllow
      case Some(Json.Bool(b)) => b
      case Some(j)            => warnings += s"plugins.enabled ${Json.show(j)} is not true|false; using default"; Default.pluginsAllow

    val preopen = fs.get("preopen") match
      case None => Default.preopenAllow
      case Some(Json.Arr(items)) =>
        val parsed = items.map {
          case Json.Str(s) => Some(s)
          case _           => None
        }
        if parsed.forall(_.isDefined) then parsed.flatten
        else { warnings += "plugins.preopen has a non-string entry; using default"; Default.preopenAllow }
      case Some(j) => warnings += s"plugins.preopen ${Json.show(j)} is not an array; using default"; Default.preopenAllow

    val procfs = fs.get("procfs") match
      case None => Default.procfsAllow
      case Some(Json.Arr(items)) =>
        val parsed = items.map {
          case Json.Str(s) =>
            val f = ProcFile.parse(s)
            if f.isEmpty then warnings += s"plugins.procfs: unknown file '$s', skipped"
            f
          case j => warnings += s"plugins.procfs ${Json.show(j)} is not a string, skipped"; None
        }
        parsed.flatten.toSet
      case Some(j) => warnings += s"plugins.procfs ${Json.show(j)} is not an array; using default"; Default.procfsAllow

    val network = fs.get("network") match
      case None               => Default.networkAllow
      case Some(Json.Bool(b)) => b
      case Some(j)            => warnings += s"plugins.network ${Json.show(j)} is not true|false; using default"; Default.networkAllow

    (enabled, preopen, procfs, network, warnings.result())

  private def parseWidgetKinds(items: List[Json]): (Option[Set[WidgetKind]], List[String]) =
    val warnings = List.newBuilder[String]
    val kinds = items.map {
      case Json.Str(s) =>
        val k = WidgetKind.parse(s)
        if k.isEmpty then warnings += s"widgets: unknown kind '$s', skipped"
        k
      case j => warnings += s"widgets ${Json.show(j)} entry is not a string, skipped"; None
    }
    (Some(kinds.flatten.toSet), warnings.result())

  /** `host` (already canonical) is kept iff it equals or is under one of `allow`'s roots (also normalized). */
  def underCap(allow: List[String], host: String): Boolean =
    val h = PreopenPolicy.normalize(host)
    allow.exists { root =>
      val r = PreopenPolicy.normalize(root)
      h == r || PreopenPolicy.under(h, r)
    }

  /** One plugin's preopen grants, capped: kept iff [[underCap]]; the second half is what got dropped. */
  def capPreopen(policy: Policy, preopen: List[Preopen]): (List[Preopen], List[Preopen]) =
    preopen.partition(p => underCap(policy.preopenAllow, p.host))

  /**
   * Every plugin, admin-capped (used both for `StrutConfig.plugins` and for
   * a single `--plugin-check` spec): `plugins.enabled=false` drops them
   * all, one warning naming `policyPath`; otherwise a `net`-tier plugin the
   * policy's `networkAllow=false` refuses is dropped (one warning —
   * "network needs both": the admin's cap and the plugin's own `net` tier
   * ask), and every surviving plugin's `preopen` is capped to
   * [[capPreopen]], one warning per dropped grant. Pure, total; never
   * drops a plugin for any other reason — `PreopenPolicy`'s own deny-list runs
   * downstream, over the capped grants, not here.
   */
  def capPlugins(policy: Policy, plugins: List[PluginSpec], policyPath: String): (List[PluginSpec], List[String]) =
    val warnings = List.newBuilder[String]
    if !policy.pluginsAllow then
      if plugins.nonEmpty then warnings += s"$policyPath: plugins disabled by policy; ${plugins.length} plugin(s) skipped"
      (Nil, warnings.result())
    else
      val kept = plugins.flatMap { spec =>
        if spec.tier == PluginTier.Net && !policy.networkAllow then
          warnings += s"$policyPath: plugins[${spec.name}]: network capability capped by policy; skipped"
          None
        else
          val (keep, dropped) = capPreopen(policy, spec.preopen)
          dropped.foreach(p => warnings += s"$policyPath: plugins[${spec.name}]: preopen ${p.host} outside the policy cap; dropped")
          Some(spec.copy(preopen = keep))
      }
      (kept, warnings.result())

  /**
   * The widget kinds the policy allows (policy's own cap, not intersected
   * with the user's choice — [[Effective.widgetKinds]]'s own doc), and one
   * warning per *enabled* user entry outside it.
   */
  def capWidgets(policy: Policy, widgets: List[WidgetEntry], policyPath: String): (Set[WidgetKind], List[String]) =
    val allowed = policy.widgetKindsAllow.getOrElse(WidgetKind.values.toSet)
    val warnings = widgets.filter(_.enabled).filterNot(e => allowed.contains(e.kind))
      .map(e => s"$policyPath: widgets[${WidgetKind.name(e.kind)}]: outside the policy cap; skipped")
    (allowed, warnings)

  /**
   * The composition: the admin [[Policy]] over a user
   * [[StrutConfig]] — pure, total, intersection only (never grants beyond
   * either side). `policyPath` names the file in every warning.
   */
  def apply(policy: Policy, user: StrutConfig): (Effective, List[String]) = apply(policy, user, DefaultPath)

  def apply(policy: Policy, user: StrutConfig, policyPath: String): (Effective, List[String]) =
    val (plugins, pluginWarnings) = capPlugins(policy, user.plugins, policyPath)
    val (widgetKinds, widgetWarnings) = capWidgets(policy, user.widgets, policyPath)
    (Effective(plugins, widgetKinds, policy.procfsAllow), pluginWarnings ++ widgetWarnings)
