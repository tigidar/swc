package core.plugin

import core.output.OutputConfig.Json
import core.widget.Align

/** Capability tier granted to a plugin (design §2); the default is `pure`. */
enum PluginTier:
  case Pure, Readonly, Net

object PluginTier:
  /** Config-file spelling; one list, shared both ways. */
  private val names = Map(Pure -> "pure", Readonly -> "readonly", Net -> "net")

  def parse(s: String): Option[PluginTier] = names.find(_._2 == s).map(_._1)

  def name(t: PluginTier): String = names(t)

/**
 * One directory grant for a `readonly`/`net` plugin: `host` is the real
 * path, `guest` the path the component sees. The config-file short form
 * `"/sys/class/thermal"` means `host == guest`.
 */
final case class Preopen(host: String, guest: String)

/**
 * One `plugins[]` entry in `StrutConfig`. Policy checks beyond
 * parsing (`$XDG_RUNTIME_DIR`, the admin cap) are done elsewhere, not
 * here.
 */
final case class PluginSpec(
  name:         String,
  path:         String,
  tier:         PluginTier = PluginTier.Pure,
  preopen:      List[Preopen] = Nil,
  budgetMs:     Int = 50,
  recycleAfter: Int = 3600,
  align:        Align = Align.End
)

object PluginConfig:

  private val NameRe = "^[a-z0-9-]{1,32}$".r

  private val EntryKeys = Set("name", "path", "tier", "preopen", "budget_ms", "recycle_after", "align")

  /** A plugin slot's place on the panel axis; `end` (beside the clock) by default. */
  private val alignNames = Map(Align.Start -> "start", Align.Center -> "center", Align.End -> "end")

  private def parsePreopen(j: Json): Option[Preopen] = j match
    case Json.Str(s)  => Some(Preopen(s, s))
    case Json.Obj(fs) =>
      (fs.get("host"), fs.get("guest")) match
        case (Some(Json.Str(h)), Some(Json.Str(g))) => Some(Preopen(h, g))
        case _                                      => None
    case _ => None

  /** One entry; `None` on any validation failure, with a warning naming it. */
  private def parseEntry(i: Int, fields: Map[String, Json]): (Option[PluginSpec], List[String]) =
    val warnings = List.newBuilder[String]
    fields.keys.foreach(k => if !EntryKeys.contains(k) then warnings += s"unknown key 'plugins[$i].$k'")

    def bad(what: String): Unit = warnings += s"plugins[$i]: $what"

    val name = fields.get("name") match
      case Some(Json.Str(s)) if NameRe.matches(s) => Some(s)
      case other                                  => bad(s"name ${other.map(Json.show).getOrElse("missing")} must match [a-z0-9-]{1,32}"); None

    val path = fields.get("path") match
      case Some(Json.Str(s)) if s.nonEmpty => Some(s)
      case other                           => bad(s"path ${other.map(Json.show).getOrElse("missing")} must be non-empty"); None

    val tier = fields.get("tier") match
      case None => Some(PluginTier.Pure)
      case Some(Json.Str(s)) =>
        val t = PluginTier.parse(s)
        if t.isEmpty then bad(s"tier \"$s\" is not pure|readonly|net")
        t
      case Some(j) => bad(s"tier ${Json.show(j)} is not pure|readonly|net"); None

    val budgetMs = fields.get("budget_ms") match
      case None => Some(50)
      case Some(Json.Num(n)) if n.isValidInt && n.toInt >= 1 && n.toInt <= 1000 => Some(n.toInt)
      case Some(j) => bad(s"budget_ms ${Json.show(j)} must be 1..1000"); None

    val recycleAfter = fields.get("recycle_after") match
      case None => Some(3600)
      case Some(Json.Num(n)) if n.isValidInt && n.toInt >= 0 => Some(n.toInt)
      case Some(j) => bad(s"recycle_after ${Json.show(j)} must be >= 0"); None

    val align = fields.get("align") match
      case None => Some(Align.End)
      case Some(Json.Str(s)) if alignNames.values.exists(_ == s) => alignNames.find(_._2 == s).map(_._1)
      case Some(j) => bad(s"align ${Json.show(j)} is not start|center|end"); None

    val preopen = fields.get("preopen") match
      case None if tier.contains(PluginTier.Readonly) || tier.contains(PluginTier.Net) =>
        // The measured-safe default, when the key is absent (not merely empty).
        Some(PreopenPolicy.ReadonlyDefault)
      case None => Some(Nil)
      case Some(Json.Arr(items)) =>
        val parsed = items.map(parsePreopen)
        if parsed.forall(_.isDefined) then Some(parsed.flatten)
        else { bad("preopen has a malformed entry"); None }
      case Some(j) => bad(s"preopen ${Json.show(j)} is not an array"); None

    val spec = for
      n  <- name
      p  <- path
      t  <- tier
      b  <- budgetMs
      r  <- recycleAfter
      po <- preopen
      a  <- align
    yield
      if !po.forall(e => e.host.startsWith("/") && e.guest.startsWith("/")) then
        bad("preopen paths must be absolute")
        None
      else if t == PluginTier.Pure && po.nonEmpty then
        warnings += s"plugins[$i]: preopen ignored on a pure plugin"
        Some(PluginSpec(n, p, t, Nil, b, r, a))
      else
        Some(PluginSpec(n, p, t, po, b, r, a))

    (spec.flatten, warnings.result())

  /** Every `plugins[]` entry; a bad one is dropped (one warning), the rest survive. A duplicate `name` keeps the first (one warning). */
  def parse(items: List[Json]): (List[PluginSpec], List[String]) =
    val warnings = List.newBuilder[String]
    val parsed = items.zipWithIndex.map {
      case (Json.Obj(fields), i) => parseEntry(i, fields)
      case (other, i)            => (None, List(s"plugins[$i]: ${Json.show(other)} is not an object"))
    }
    parsed.foreach { case (_, ws) => warnings ++= ws }

    val seen = scala.collection.mutable.Set.empty[String]
    val specs = List.newBuilder[PluginSpec]
    parsed.foreach {
      case (Some(spec), _) =>
        if seen.contains(spec.name) then warnings += s"plugins: duplicate name '${spec.name}', keeping the first"
        else { seen += spec.name; specs += spec }
      case (None, _) => ()
    }
    (specs.result(), warnings.result())

  private def renderPreopen(p: Preopen): Json =
    if p.host == p.guest then Json.Str(p.host)
    else Json.Obj(Map("host" -> Json.Str(p.host), "guest" -> Json.Str(p.guest)))

  def render(p: PluginSpec): Json =
    Json.Obj(Map(
      "name"          -> Json.Str(p.name),
      "path"          -> Json.Str(p.path),
      "tier"          -> Json.Str(PluginTier.name(p.tier)),
      "preopen"       -> Json.Arr(p.preopen.map(renderPreopen)),
      "budget_ms"     -> Json.Num(BigDecimal(p.budgetMs)),
      "recycle_after" -> Json.Num(BigDecimal(p.recycleAfter)),
      "align"         -> Json.Str(alignNames(p.align))
    ))
