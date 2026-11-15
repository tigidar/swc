package core.config

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal
import scala.util.matching.Regex

import core.output.OutputConfig.Json
import core.output.WorkspaceId
import core.state.{DecorationPref, WindowRule}

/**
 * The `windowRules` key of `/etc/swc/config.json` (after
 * `overrides.json`) — a list of `{ appIdPattern, output?, workspace?,
 * floating?, follow?, decorations? }` entries, checked in order at map time
 * ([[core.state.WindowHandler.mapWindow]]); `decorations` is
 * checked earlier, at the initial commit ([[core.windows.Decoration.modeFor]]). A rule is a user setting (it can
 * route or focus a window, never grant anything), so the key is
 * [[ConfigOverrides.Overridable]].
 */
object WindowRulesConfig:

  /**
   * The rules in file order, plus one warning per dropped entry or field.
   * Never throws: invalid JSON gives an empty list and one warning. A
   * missing `windowRules` key is not a warning. An entry with no
   * `appIdPattern`, an unparseable one, an invalid regex, or a non-integer
   * or out-of-range (outside 1-9) `workspace` drops that whole entry (one warning); any other field with
   * the wrong type drops just that field and the entry survives.
   */
  def parse(json: String): (List[WindowRule], List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          top.get("windowRules") match
            case None | Some(Json.Null) => (Nil, Nil)
            case Some(Json.Arr(items)) =>
              val parsed = items.zipWithIndex.map { case (v, i) => entry(i, v) }
              (parsed.flatMap(_._1), parsed.flatMap(_._2))
            case Some(other) => (Nil, List(s"config: windowRules ${Json.show(other)} is not an array; ignored"))
        case _ => (Nil, List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (Nil, List(s"config: invalid JSON (${e.getMessage}); ignored"))

  private def validRegex(pattern: String): Boolean =
    try { val _: Regex = pattern.r; true }
    catch case _: java.util.regex.PatternSyntaxException => false

  private def entry(index: Int, v: Json): (Option[WindowRule], List[String]) =
    v match
      case Json.Obj(fields) =>
        val warnings = List.newBuilder[String]

        val appIdPattern: Option[String] = fields.get("appIdPattern") match
          case Some(Json.Str(s)) if validRegex(s) => Some(s)
          case Some(Json.Str(s)) =>
            warnings += s"config: windowRules[$index]: appIdPattern \"$s\" is not a valid regex; entry skipped"
            None
          case Some(j) =>
            warnings += s"config: windowRules[$index]: appIdPattern ${Json.show(j)} is not a string; entry skipped"
            None
          case None =>
            warnings += s"config: windowRules[$index]: missing appIdPattern; entry skipped"
            None

        val output: Option[String] = fields.get("output") match
          case None | Some(Json.Null) => None
          case Some(Json.Str(s)) => Some(s)
          case Some(j) =>
            warnings += s"config: windowRules[$index]: output ${Json.show(j)} is not a string; ignored"
            None

        var workspaceFatal = false
        val workspace: Option[Int] = fields.get("workspace") match
          case None | Some(Json.Null) => None
          case Some(Json.Num(n)) if n.isValidInt && WorkspaceId.isValid(n.toInt) => Some(n.toInt)
          case Some(Json.Num(n)) if n.isValidInt =>
            // WindowHandler.placeWindow builds a WorkspaceId from it.
            warnings += s"config: windowRules[$index]: workspace ${n.toInt} is outside 1-9; entry skipped"
            workspaceFatal = true
            None
          case Some(j) =>
            warnings += s"config: windowRules[$index]: workspace ${Json.show(j)} is not an integer; entry skipped"
            workspaceFatal = true
            None

        val floating: Option[Boolean] = fields.get("floating") match
          case None | Some(Json.Null) => None
          case Some(Json.Bool(b)) => Some(b)
          case Some(j) =>
            warnings += s"config: windowRules[$index]: floating ${Json.show(j)} is not a boolean; ignored"
            None

        val follow: Option[Boolean] = fields.get("follow") match
          case None | Some(Json.Null) => None
          case Some(Json.Bool(b)) => Some(b)
          case Some(j) =>
            warnings += s"config: windowRules[$index]: follow ${Json.show(j)} is not a boolean; ignored"
            None

        val decorations: Option[DecorationPref] = fields.get("decorations") match
          case None | Some(Json.Null) => None
          case Some(Json.Str(s)) if DecorationPref.parse(s).isDefined => DecorationPref.parse(s)
          case Some(j) =>
            warnings += s"config: windowRules[$index]: decorations ${Json.show(j)} is not server|client; ignored"
            None

        if appIdPattern.isEmpty || workspaceFatal then (None, warnings.result())
        else
          (appIdPattern.map(p => WindowRule(p, output, workspace, floating, follow, decorations)), warnings.result())
      case other =>
        (None, List(s"config: windowRules[$index]: entry ${Json.show(other)} is not an object; ignored"))
