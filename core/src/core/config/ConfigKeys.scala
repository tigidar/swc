package core.config

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json

/**
 * Each section reader of `/etc/swc/config.json` < `overrides.json`
 * picks the key paths it asks for and says nothing about a sibling it does
 * not recognise (`idle.timeoutSecond`, a typo for `idle.timeoutSeconds`,
 * parses as absent, not rejected). [[ConfigOverrides.allowed]] catches an
 * unclassified **top-level** key of `overrides.json` alone; nothing catches
 * one in `/etc/swc/config.json`, and neither file is checked below the top.
 *
 * This is the one table of every [[ConfigOverrides.Overridable]] and
 * [[ConfigOverrides.SystemOnly]] key path; [[unknown]] folds into
 * [[core.output.ConfigReload.parse]] like any other section's warnings, so a
 * misspelt key rejects a reload (and fails `check-config`) the same way a
 * bad value does. [[ConfigOverrides.Foreign]] keys (`strut`, `agentui`) are
 * never descended into — another reader owns them. `focus` and `ipcSockets`
 * already reject a sibling key themselves ([[core.windows.FocusCue.parse]],
 * [[core.ipc.IpcSocketsConfig.parse]]); this table still lists their shape,
 * for one picture of every key, but `ipcSockets`'s entries are left opaque
 * (its socket names are not a `core.config` constant) rather than repeated
 * here out of date.
 */
object ConfigKeys:

  /** A key path's shape, for how far [[unknown]] descends past it. */
  private enum Node:
    /** A scalar, or (`ipcSockets`) an object this table does not look inside. */
    case Leaf
    /** A fixed object: every key not in `children` is unknown. */
    case Obj(children: Map[String, Node])
    /** An object keyed by caller-chosen names (`outputs`): every entry checked against `entry`. */
    case DynObj(entry: Node)
    /** An array (`windowRules`): every item checked against `entry`. */
    case Arr(entry: Node)

  import Node.*

  private val position: Node   = Obj(Map("x" -> Leaf, "y" -> Leaf))
  private val outputEntry: Node = Obj(Map(
    "mode" -> Leaf, "scale" -> Leaf, "transform" -> Leaf, "position" -> position, "mirror" -> Leaf))

  private val windowRuleEntry: Node = Obj(Map(
    "appIdPattern" -> Leaf, "output" -> Leaf, "workspace" -> Leaf,
    "floating" -> Leaf, "follow" -> Leaf, "decorations" -> Leaf))

  /**
   * [[ConfigOverrides.Overridable]] and [[ConfigOverrides.SystemOnly]], by
   * top-level key — the `settings` tree `nix/modules/desktop-config.nix`
   * generates (`fileSettings`), plus `agent`. Every key both modules
   * generate is read by some section reader; there is no generated-but-unread
   * key today.
   */
  private val sections: Map[String, Node] = Map(
    "outputs" -> DynObj(outputEntry),
    "keyboard" -> Obj(Map(
      "xkb"    -> Obj(Map("layout" -> Leaf, "variant" -> Leaf, "options" -> Leaf)),
      "repeat" -> Obj(Map("rate" -> Leaf, "delay" -> Leaf)))),
    "pointer"  -> Obj(Map("naturalScroll" -> Leaf, "leftHanded" -> Leaf, "accelProfile" -> Leaf, "accelSpeed" -> Leaf)),
    "touchpad" -> Obj(Map("naturalScroll" -> Leaf, "tapping" -> Leaf, "disableWhileTyping" -> Leaf)),
    "cursor"   -> Obj(Map("theme" -> Leaf, "size" -> Leaf)),
    "idle"     -> Obj(Map("timeoutSeconds" -> Leaf, "screenOffTimeoutSec" -> Leaf)),
    "gamma"    -> Leaf,
    "layout"   -> Obj(Map("masterStack" -> Obj(Map("ratio" -> Leaf, "count" -> Leaf)))),
    "terminal" -> Leaf,
    "startupScreenCycle"    -> Leaf,
    "screenCycleOffSeconds" -> Leaf,
    "decorations" -> Leaf,
    "focus"       -> Obj(Map("indicator" -> Leaf, "borderPx" -> Leaf, "shade" -> Leaf, "colour" -> Leaf)),
    "windowRules" -> Arr(windowRuleEntry),
    "ipcSockets"  -> Leaf,
    "agent"       -> Obj(Map("command" -> Leaf, "socket" -> Leaf, "env" -> Leaf, "wipeCommand" -> Leaf))
  )

  /**
   * One warning per key path in `json` that is not in [[sections]] (top
   * level) or not known under a section with a fixed shape, naming the full
   * path (`idle.timeoutSecond`, `outputs.eDP-1.scal`, `windowRules[0].appid`).
   * [[ConfigOverrides.Foreign]] keys are skipped, never descended into. A
   * path whose value has the wrong shape (an object where a scalar is known,
   * or vice versa) is left to that section reader's own warning — never
   * thrown here, never duplicated. Invalid JSON or a non-object top level is
   * every other reader's warning already.
   */
  def unknown(json: String): List[String] =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case top: Json.Obj => walkTop(top)
        case _              => Nil
    catch case NonFatal(_) => Nil

  private def walkTop(top: Json.Obj): List[String] =
    top.fields.toList.sortBy(_._1).flatMap { (k, v) =>
      if ConfigOverrides.Foreign(k) then Nil
      else sections.get(k) match
        case Some(node) => walk(k, node, v)
        case None       => List(s"config: $k is not a known config key; ignored")
    }

  private def walk(path: String, node: Node, v: Json): List[String] = (node, v) match
    case (Leaf, _) => Nil
    case (Obj(children), Json.Obj(fields)) =>
      fields.toList.sortBy(_._1).flatMap { (k, cv) =>
        children.get(k) match
          case Some(child) => walk(s"$path.$k", child, cv)
          case None        => List(s"config: $path.$k is not a known config key; ignored")
      }
    case (DynObj(entry), Json.Obj(fields)) =>
      fields.toList.sortBy(_._1).flatMap { (name, cv) => walk(s"$path.$name", entry, cv) }
    case (Arr(entry), Json.Arr(items)) =>
      items.zipWithIndex.flatMap { (iv, i) => walk(s"$path[$i]", entry, iv) }
    case _ => Nil
