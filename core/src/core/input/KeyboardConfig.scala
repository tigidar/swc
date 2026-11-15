package core.input

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json

/**
 * The `keyboard` section of `/etc/swc/config.json` —
 * `keyboard.xkb.{layout,variant,options}` and `keyboard.repeat.{rate,delay}`
 * (`nix/modules/desktop-config.nix`). Applied to every keyboard as it is
 * added and again on `reload-config`; a virtual keyboard keeps the keymap
 * its client uploads and takes only the repeat settings.
 *
 * Before this the shell compiled `xkb_keymap_new_from_names(ctx, NULL, …)`
 * (the `XKB_DEFAULT_*` env or `us`) and hardcoded repeat 25/600, so the
 * documented options had no effect.
 */
final case class KeyboardConfig(layout: String, variant: String, options: String, repeatRate: Int, repeatDelay: Int)

object KeyboardConfig:

  val default: KeyboardConfig = KeyboardConfig("us", "", "", repeatRate = 25, repeatDelay = 600)

  val RateRange: (Int, Int)  = (1, 100)
  val DelayRange: (Int, Int) = (100, 5000)

  /** Longest xkb name accepted, in UTF-8 bytes: the strings reach libxkbcommon. */
  val MaxNameBytes = 256

  /**
   * The keyboard settings, plus one warning per dropped or clamped value.
   * Never throws: invalid JSON gives the default and one warning. Missing or
   * null sections and keys are not warnings; an empty `layout` is the default.
   */
  def parse(json: String): (KeyboardConfig, List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          val warnings = List.newBuilder[String]
          def section(fields: Map[String, Json], key: String, path: String): Map[String, Json] =
            fields.get(key) match
              case None | Some(Json.Null) => Map.empty
              case Some(Json.Obj(f))      => f
              case Some(j) =>
                warnings += s"config: $path ${Json.show(j)} is not an object; ignored"
                Map.empty
          val keyboard = section(top, "keyboard", "keyboard")
          val xkb      = section(keyboard, "xkb", "keyboard.xkb")
          val repeat   = section(keyboard, "repeat", "keyboard.repeat")

          def name(key: String): Option[String] =
            val path = s"keyboard.xkb.$key"
            xkb.get(key) match
              case None | Some(Json.Null) => None
              case Some(Json.Str(s)) =>
                nameProblem(s) match
                  case Some(why) =>
                    warnings += s"config: $path $why; ignored"
                    None
                  case None => Some(s)
              case Some(j) =>
                warnings += s"config: $path ${Json.show(j)} is not a string; ignored"
                None

          def int(key: String, range: (Int, Int)): Option[Int] =
            val path = s"keyboard.repeat.$key"
            val (lo, hi) = range
            repeat.get(key) match
              case None | Some(Json.Null) => None
              case Some(Json.Num(n)) if n.isWhole =>
                if n < lo then
                  warnings += s"config: $path $n is below $lo; clamped to $lo"
                  Some(lo)
                else if n > hi then
                  warnings += s"config: $path $n is above $hi; clamped to $hi"
                  Some(hi)
                else Some(n.toInt)
              case Some(j) =>
                warnings += s"config: $path ${Json.show(j)} is not a whole number; ignored"
                None

          val cfg = KeyboardConfig(
            layout      = name("layout").filter(_.nonEmpty).getOrElse(default.layout),
            variant     = name("variant").getOrElse(default.variant),
            options     = name("options").getOrElse(default.options),
            repeatRate  = int("rate", RateRange).getOrElse(default.repeatRate),
            repeatDelay = int("delay", DelayRange).getOrElse(default.repeatDelay))
          (cfg, warnings.result())
        case _ => (default, List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (default, List(s"config: invalid JSON (${e.getMessage}); ignored"))

  /** Why an xkb name string cannot be handed to libxkbcommon, if it cannot. */
  def nameProblem(s: String): Option[String] =
    val bytes = s.getBytes("UTF-8").length
    if s.exists(Character.isISOControl) then Some("holds a control character")
    else if bytes > MaxNameBytes then Some(s"is $bytes bytes, longer than $MaxNameBytes")
    else None

  /** `us`, `de(nodeadkeys)`: the layout and, when set, its variant. */
  def describe(c: KeyboardConfig): String =
    if c.variant.isEmpty then c.layout else s"${c.layout}(${c.variant})"

  /** Logged each time the settings are applied to a keyboard. */
  def logLine(c: KeyboardConfig): String =
    s"[compositor] keyboard: xkb ${describe(c)} options '${c.options}' repeat ${c.repeatRate}/${c.repeatDelay}"

  /** A virtual keyboard: the client's keymap stays, the repeat settings apply. */
  def virtualLogLine(c: KeyboardConfig): String =
    s"[compositor] keyboard: virtual, client keymap kept; repeat ${c.repeatRate}/${c.repeatDelay}"

  /** libxkbcommon returned no keymap for `c`; `kept` = what the keyboard keeps. */
  def rejectedLine(c: KeyboardConfig, kept: String): String =
    s"[compositor] keyboard: xkb layout '${c.layout}' variant '${c.variant}' rejected; keeping $kept"
