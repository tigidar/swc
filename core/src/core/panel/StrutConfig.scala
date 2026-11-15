package core.panel

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json
import core.plugin.{PluginConfig, PluginSpec}

/**
 * strut's own config file, `$XDG_CONFIG_HOME/strut/config.json`
 * — not swc's `/etc/swc/config.json`. `autohide`/`graceMs`/`stripPx` are the
 * fields auto-hide needs; parsed and carried here, not acted on yet.
 * `clock_format` is the clock widget's [[ClockFormat]].
 * `sensorPollMs` is the thermal/memory/battery widgets' poll interval,
 * off the hot path — default ~1 Hz, same cadence as the clock
 * tick. `plugins` is the WASM plugin list. `widgets` is
 * the widget list — [[WidgetConfig.default]] when the key is
 * absent.
 */
final case class StrutConfig(
  panel:    PanelConfig,
  autohide: Boolean = false,
  graceMs:  Int = 300,
  stripPx:  Int = 2,
  clockFormat: ClockFormat = ClockFormat.Default,
  sensorPollMs: Int = 1000,
  plugins: List[PluginSpec] = Nil,
  widgets: List[WidgetEntry] = WidgetConfig.default
)

object StrutConfig:

  val Default: StrutConfig = StrutConfig(PanelConfig(Edge.Top, 32))

  private val KnownKeys =
    Set("edge", "thickness", "layer", "exclusive", "autohide", "grace_ms", "strip_px", "clock_format",
      "sensor_poll_ms", "plugins", "widgets")

  /**
   * Keys as the compositor's start-up read does (`OutputConfig.parse`):
   * an invalid field keeps that field's default and adds one warning naming the
   * key and the bad value; an unrecognised key adds one `unknown key` warning;
   * invalid JSON or a non-object top level gives [[Default]] and one warning.
   * Never throws.
   */
  def parse(json: String): (StrutConfig, List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case o: Json.Obj =>
          val (cfg, warnings) = fromJson(o)
          (cfg, warnings.map(_._2))
        case _ => (Default, List("top level is not an object; using defaults"))
    catch case NonFatal(e) => (Default, List(s"invalid JSON (${e.getMessage}); using defaults"))

  /**
   * [[parse]] of an already-parsed object, each warning tagged with the
   * top-level key it is about, so the file that key came
   * from can be named ([[StrutLayers]]).
   */
  def fromJson(obj: Json.Obj): (StrutConfig, List[(String, String)]) =
    val top = obj.fields
    val warnings = List.newBuilder[(String, String)]
    def field[A](key: String, expected: String)(f: PartialFunction[Json, Option[A]]): Option[A] =
      top.get(key) match
        case None | Some(Json.Null) => None
        case Some(j) =>
          val r = f.applyOrElse(j, (_: Json) => None)
          if r.isEmpty then warnings += key -> s"$key ${Json.show(j)} is not $expected; using default"
          r

    val edge = field("edge", "top|bottom|left|right") { case Json.Str(s) => Edge.parse(s) }
    val thickness = field("thickness", "a positive integer") {
      case Json.Num(n) => Option.when(n.isValidInt && n.toInt > 0)(n.toInt)
    }
    val layer = field("layer", "background|bottom|top|overlay") { case Json.Str(s) => PanelLayer.parse(s) }
    val exclusive = field("exclusive", "true|false") { case Json.Bool(b) => Some(b) }
    val autohide = field("autohide", "true|false") { case Json.Bool(b) => Some(b) }
    val graceMs = field("grace_ms", "a non-negative integer") {
      case Json.Num(n) => Option.when(n.isValidInt && n.toInt >= 0)(n.toInt)
    }
    val resolvedThickness = thickness.getOrElse(Default.panel.thickness)
    val stripPx = field("strip_px", s"an integer from 1 to $resolvedThickness") {
      case Json.Num(n) => Option.when(n.isValidInt && n.toInt >= 1 && n.toInt <= resolvedThickness)(n.toInt)
    }

    val clockFormat = field("clock_format", s"a format of ${ClockFormat.Directives.map(d => s"%$d").mkString(" ")} and text") {
      case Json.Str(s) => ClockFormat.parse(s).toOption
    }
    val sensorPollMs = field("sensor_poll_ms", "a positive integer") {
      case Json.Num(n) => Option.when(n.isValidInt && n.toInt > 0)(n.toInt)
    }

    val (plugins, pluginWarnings) = top.get("plugins") match
      case None | Some(Json.Null) => (Default.plugins, Nil)
      case Some(Json.Arr(items))  => PluginConfig.parse(items)
      case Some(j)                => (Default.plugins, List(s"plugins ${Json.show(j)} is not an array; using defaults"))
    warnings ++= pluginWarnings.map("plugins" -> _)

    // Default.widgets is not re-validated here: the "not yet implemented" warning
    // (radio, locks — design §7's own default set) only fires for an explicit
    // widgets[] a user actually wrote, same shortcut as plugins' own Default.plugins.
    val (widgets, widgetWarnings) = top.get("widgets") match
      case None | Some(Json.Null) => (Default.widgets, Nil)
      case Some(Json.Arr(items))  => WidgetConfig.parse(items)
      case Some(j)                => (Default.widgets, List(s"widgets ${Json.show(j)} is not an array; using defaults"))
    warnings ++= widgetWarnings.map("widgets" -> _)

    top.keys.foreach(k => if !KnownKeys.contains(k) then warnings += k -> s"unknown key '$k'")

    val cfg = StrutConfig(
      panel = PanelConfig(
        edge.getOrElse(Default.panel.edge),
        resolvedThickness,
        layer.getOrElse(Default.panel.layer),
        exclusive.getOrElse(Default.panel.exclusive)
      ),
      autohide = autohide.getOrElse(Default.autohide),
      graceMs = graceMs.getOrElse(Default.graceMs),
      stripPx = stripPx.getOrElse(Default.stripPx),
      clockFormat = clockFormat.getOrElse(Default.clockFormat),
      sensorPollMs = sensorPollMs.getOrElse(Default.sensorPollMs),
      plugins = plugins,
      widgets = widgets
    )
    (cfg, warnings.result())

  /** The inverse of [[parse]]: every field, always. */
  def render(c: StrutConfig): String = writeToString[Json](fields(c))(using Json.codec)

  /**
   * What the configuration popup writes over the file it read —
   * [[render]]'s fields replace theirs, every other key of an existing
   * top-level object (a key a newer strut knows, strut's own does not model)
   * is kept as it was. Unreadable or non-object `existing` is replaced.
   */
  def renderOver(existing: Option[String], c: StrutConfig): String =
    val mine = fields(c).fields
    val kept = existing.flatMap { text =>
      try
        readFromString[Json](text, Json.readerConfig)(using Json.codec) match
          case Json.Obj(top) => Some(top -- mine.keys)
          case _             => None
      catch case NonFatal(_) => None
    }.getOrElse(Map.empty)
    writeToString[Json](Json.Obj(kept ++ mine))(using Json.codec)

  /** Every field of `c` as the JSON object [[parse]] reads. */
  def fields(c: StrutConfig): Json.Obj =
    Json.Obj(Map(
      "edge" -> Json.Str(Edge.name(c.panel.edge)),
      "thickness" -> Json.Num(BigDecimal(c.panel.thickness)),
      "layer" -> Json.Str(PanelLayer.name(c.panel.layer)),
      "exclusive" -> Json.Bool(c.panel.exclusive),
      "autohide" -> Json.Bool(c.autohide),
      "grace_ms" -> Json.Num(BigDecimal(c.graceMs)),
      "strip_px" -> Json.Num(BigDecimal(c.stripPx)),
      "clock_format" -> Json.Str(c.clockFormat.show),
      "sensor_poll_ms" -> Json.Num(BigDecimal(c.sensorPollMs)),
      "plugins" -> Json.Arr(c.plugins.map(PluginConfig.render)),
      "widgets" -> Json.Arr(c.widgets.map(WidgetConfig.render))
    ))
