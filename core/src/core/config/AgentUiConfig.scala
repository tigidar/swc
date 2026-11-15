package core.config

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.chat.ChatWindow
import core.config.ConfigOverrides.Read
import core.output.OutputConfig.Json

/** The agentica window's cell font (agentica-window design §4, round 2 item 5). */
enum AgentUiFont(val name: String):
  case Spleen16x32 extends AgentUiFont("16x32")
  case Spleen8x16  extends AgentUiFont("8x16")
  /** Accepted now, drawn once the face is available; until then the window falls back to 16x32. */
  case Spleen12x24 extends AgentUiFont("12x24")

object AgentUiFont:
  def fromName(s: String): Option[AgentUiFont] = values.find(_.name == s)

/**
 * The agentica window's settings (agentica-window design §Operator
 * decisions round 2, item 4) — the `agentui` section of the user's
 * `overrides.json` over the defaults the NixOS module declares, cut to the
 * keys the module lets the user administer.
 */
final case class AgentUiConfig(
  font:            AgentUiFont,
  sidebarColumns:  Int,
  wipeOnLock:      Boolean,
  transcriptLines: Int
)

/**
 * Effective config: [[AgentUiConfig.Default]] < `defaults` of the policy file
 * (`/etc/swc/agentui.json`) < the `agentui` section of
 * `overrides.json`, merged with [[JsonOverlay.deep]]. The policy file's
 * `overridable` is the allowlist: a key of the user's section outside it is
 * dropped with one warning naming the key and the file, so an administrator
 * locks a key by leaving it out (`overridable: []` locks them all). No policy
 * file → no declared defaults and every key overridable.
 *
 * Every problem is a warning naming its file, never an exception: a value of
 * the wrong type or out of range is dropped from its own layer, so the layer
 * below (the admin's default, else the built-in one) stands.
 *
 * The overlay is shared with strut's reader ([[core.panel.StrutLayers]]) by
 * staying in `core`: callers outside it hand file text in ([[Read]]) and get
 * an [[AgentUiConfig]] back, never a `Json` tree (`Json` is `private[core]`).
 */
object AgentUiConfig:

  /** The section of `overrides.json` this reader owns ([[ConfigOverrides.Foreign]] for swc). */
  val Key = "agentui"

  /** `$SWC_AGENTUI_CONFIG` overrides it (checks, a dev shell). */
  val PolicyPath = "/etc/swc/agentui.json"

  val Keys: List[String] = List("font", "sidebarColumns", "wipeOnLock", "transcriptLines")

  /** `wipeOnLock` is the operator's aggressive choice; 18 columns are the window's initial value, 2 000 lines the transcript cap. */
  val Default: AgentUiConfig = AgentUiConfig(AgentUiFont.Spleen16x32, 18, wipeOnLock = true, ChatWindow.MaxLines)

  val MaxSidebarColumns = 120

  /** The admin's layer: declared defaults and the user-administrable keys. */
  final case class Policy(defaults: Json.Obj, overridable: Set[String])

  /** No policy file: nothing declared, all keys the user's. */
  val BuiltinPolicy: Policy = Policy(Json.Obj(Map.empty), Keys.toSet)

  /**
   * The effective config, every warning (each naming its file), and the
   * files rejected whole (unreadable, untrusted, invalid JSON, not an
   * object, a section that is not an object) — on a re-read the window keeps
   * its running config while one is.
   */
  final case class Loaded(config: AgentUiConfig, warnings: List[String], rejected: List[String] = Nil)

  private def parseText(path: String, text: String): Either[String, Json] =
    if text.trim.isEmpty then Right(Json.Obj(Map.empty))
    else
      try Right(readFromString[Json](text, Json.readerConfig)(using Json.codec))
      catch case NonFatal(e) => Left(s"$path: invalid JSON (${e.getMessage}); ignored")

  private def topLevel(r: Read): Either[String, Option[Json.Obj]] =
    r.text match
      case None              => Right(None)
      case Some(Left(why))   => Left(s"$why; ignored")
      case Some(Right(text)) =>
        parseText(r.path, text).flatMap {
          case o: Json.Obj => Right(Some(o))
          case _           => Left(s"${r.path}: top level is not an object; ignored")
        }

  /** Why `v` is not a valid value for `key`, or `None`. */
  def problem(key: String, v: Json): Option[String] =
    def int(lo: Int, hi: Int) = v match
      case Json.Num(n) if n.isValidInt && n.toInt >= lo && n.toInt <= hi => None
      case _ => Some(s"$key ${Json.show(v)} is not an integer in $lo..$hi")
    key match
      case "font" => v match
        case Json.Str(s) if AgentUiFont.fromName(s).isDefined => None
        case _ => Some(s"font ${Json.show(v)} is not one of ${AgentUiFont.values.map(f => s"\"${f.name}\"").mkString(", ")}")
      case "sidebarColumns"  => int(0, MaxSidebarColumns)
      case "transcriptLines" => int(1, ChatWindow.MaxLines)
      case "wipeOnLock" => v match
        case Json.Bool(_) => None
        case _            => Some(s"wipeOnLock ${Json.show(v)} is not true or false")
      case _ => Some(s"$key is not an agentui key (${Keys.mkString(", ")})")

  /** `layer`'s fields that are valid agentui values, and one warning per field dropped (`prefix` names the file and object). */
  def valid(prefix: String, layer: Json.Obj): (Json.Obj, List[String]) =
    val dropped = layer.fields.toList.sortBy(_._1).flatMap((k, v) => problem(k, v).map(w => s"$prefix$w; ignored"))
    (Json.Obj(layer.fields.filter((k, v) => problem(k, v).isEmpty)), dropped)

  /**
   * `json` over [[Default]]: every valid key taken, every other one a
   * warning (no file prefix: the caller knows which file it parsed).
   */
  def parse(json: Json): (AgentUiConfig, List[String]) =
    json match
      case o: Json.Obj =>
        val (ok, warnings) = valid("", o)
        val f = ok.fields
        val cfg = AgentUiConfig(
          font = f.get("font").collect { case Json.Str(s) => s }.flatMap(AgentUiFont.fromName).getOrElse(Default.font),
          sidebarColumns = f.get("sidebarColumns").collect { case Json.Num(n) => n.toInt }.getOrElse(Default.sidebarColumns),
          wipeOnLock = f.get("wipeOnLock").collect { case Json.Bool(b) => b }.getOrElse(Default.wipeOnLock),
          transcriptLines = f.get("transcriptLines").collect { case Json.Num(n) => n.toInt }.getOrElse(Default.transcriptLines))
        (cfg, warnings)
      case other => (Default, List(s"agentui ${Json.show(other)} is not an object; defaults"))

  /**
   * `overrides` laid over `defaults` with [[JsonOverlay.deep]], `overrides`
   * first cut to `allowlist`: each key outside it is dropped with a warning
   * naming the key and `overridesPath`.
   */
  def overlay(defaults: Json.Obj, overrides: Json.Obj, allowlist: Set[String], overridesPath: String): (Json.Obj, List[String]) =
    val locked = overrides.fields.keys.toList.sorted.filterNot(allowlist).map { k =>
      s"$overridesPath: $Key.$k is not user-administrable (not in the overridable list); ignored"
    }
    val kept = Json.Obj(overrides.fields.filter((k, _) => allowlist(k)))
    JsonOverlay.deep(defaults, kept) match
      case o: Json.Obj => (o, locked)
      case _           => (defaults, locked)

  /** The policy file (`/etc/swc/agentui.json`): absent → [[BuiltinPolicy]]; a bad field → its built-in value. */
  def policy(r: Read): (Policy, List[String]) =
    topLevel(r) match
      case Left(w)        => (BuiltinPolicy, List(w))
      case Right(None)    => (BuiltinPolicy, Nil)
      case Right(Some(o)) =>
        val unknown = o.fields.keys.toList.sorted.filterNot(Set("defaults", "overridable"))
          .map(k => s"${r.path}: $k is not a policy key (defaults, overridable); ignored")
        val (defaults, dw) = o.fields.get("defaults") match
          case None              => (Json.Obj(Map.empty): Json.Obj, Nil)
          case Some(d: Json.Obj) => valid(s"${r.path}: defaults.", d)
          case Some(j)           => (Json.Obj(Map.empty): Json.Obj, List(s"${r.path}: defaults ${Json.show(j)} is not an object; ignored"))
        val (overridable, ow) = o.fields.get("overridable") match
          case None => (BuiltinPolicy.overridable, Nil)
          case Some(Json.Arr(items)) =>
            val names = items.collect { case Json.Str(s) => s }
            val bad = items.filter {
              case Json.Str(s) => !Keys.contains(s)
              case _           => true
            }.map(j => s"${r.path}: overridable entry ${Json.show(j)} is not an agentui key; ignored")
            (names.filter(Keys.contains).toSet, bad)
          case Some(j) =>
            // Fail closed: a malformed allowlist locks everything rather than opening it.
            (Set.empty[String], List(s"${r.path}: overridable ${Json.show(j)} is not an array; nothing is user-administrable"))
        (Policy(defaults, overridable), unknown ++ dw ++ ow)

  /** The `agentui` object of `overrides.json`; `None` with no warning when the file or the section is absent. */
  def section(r: Read): (Option[Json.Obj], List[String]) =
    topLevel(r) match
      case Left(w)        => (None, List(w))
      case Right(None)    => (None, Nil)
      case Right(Some(o)) =>
        o.fields.get(Key) match
          case None | Some(Json.Null) => (None, Nil)
          case Some(s: Json.Obj)      => (Some(s), Nil)
          case Some(j)                => (None, List(s"${r.path}: $Key ${Json.show(j)} is not an object; ignored"))

  /** [[Default]] < the policy's `defaults` < the allowed, valid keys of `overrides.json`'s `agentui`. */
  def load(policyFile: Read, overrides: Read): Loaded =
    val (pol, pw) = policy(policyFile)
    val (sec, sw) = section(overrides)
    val (over, ow) = sec.fold[(Json.Obj, List[String])]((Json.Obj(Map.empty), Nil))(valid(s"${overrides.path}: $Key.", _))
    val (merged, lw) = overlay(pol.defaults, over, pol.overridable, overrides.path)
    val (cfg, rest) = parse(merged)
    val rejected = List(policyFile -> topLevel(policyFile).isLeft, overrides -> (sec.isEmpty && sw.nonEmpty))
      .collect { case (r, true) => r.path }
    Loaded(cfg, pw ++ sw ++ ow ++ lw ++ rest, rejected)

  /** One line for the log: the effective values. */
  def show(c: AgentUiConfig): String =
    s"font ${c.font.name}, sidebarColumns ${c.sidebarColumns}, wipeOnLock ${c.wipeOnLock}, transcriptLines ${c.transcriptLines}"
