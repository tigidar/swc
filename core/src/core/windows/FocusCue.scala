package core.windows

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.geometry.Rect
import core.output.OutputConfig.Json
import core.state.CompositorState
import core.widget.Colour

/**
 * Focus indication. Pure: which cue a window gets, the `focus`
 * config key, the border's geometry and which window counts as focused.
 * The content of a window is never touched; the cue depends on who draws
 * its title bar:
 *
 *  - a window with a compositor-drawn bar: the bar of an
 *    unfocused window is shaded ([[Cue.TitleShade]]), the focused one is
 *    normal;
 *  - a window without one: a thin border inside the **focused** window's
 *    rectangle ([[Cue.Border]]); unfocused windows get none.
 *
 * No cue at all when one window is all that is visible (the
 * shown windows of every output's active workspace count exactly one):
 * nothing competes for focus, so nothing needs a mark. The border's
 * colour is `focus.colour` (`#rrggbb`), default a dark red that stays
 * readable at night.
 *
 * The border is drawn **inset**, over the outer `borderPx` rows and columns
 * of the client: the layouts leave no gap between tiles, so a border outside
 * the window would cover its neighbour or need a layout change.
 */
object FocusCue:

  enum Indicator:
    case Auto, Off

  object Indicator:
    def parse(s: String): Option[Indicator] = s match
      case "auto" => Some(Auto)
      case "off"  => Some(Off)
      case _      => None

  val MinBorderPx: Int = 1
  val MaxBorderPx: Int = 8
  val DefaultBorderPx: Int = 2
  /** Percent towards black of an unfocused bar's colours: slight. */
  val DefaultShade: Int = 30

  /** The default border colour, a dark red (not a colour any headless check counts). */
  val DefaultBorderColour: Colour = Colour.argb(0xff7f1d1dL)

  /**
   * `focus` of `/etc/swc/config.json`: `indicator` `auto`|`off`, `borderPx` 1..8,
   * `shade` 0..100 (0 = none), `colour` `#rrggbb` (the border; opaque).
   */
  final case class Config(
    indicator: Indicator = Indicator.Auto,
    borderPx: Int = DefaultBorderPx,
    shade: Int = DefaultShade,
    colour: Colour = DefaultBorderColour
  )

  val default: Config = Config()

  enum Cue:
    /** Draw the title bar with its unfocused palette, `strength` percent towards black. */
    case TitleShade(strength: Int)
    /** Four rects `px` wide inside the window's rectangle. */
    case Border(px: Int, colour: Colour)
    case NoCue

  /**
   * The cue table: per window, from whether swc draws its bar and whether it
   * has focus. `alone` ([[alone]]): one visible window on all outputs → no cue.
   */
  def cue(decorated: Boolean, focused: Boolean, cfg: Config, alone: Boolean = false): Cue =
    if cfg.indicator == Indicator.Off || alone then Cue.NoCue
    else if decorated then
      if focused || cfg.shade <= 0 then Cue.NoCue else Cue.TitleShade(math.min(cfg.shade, 100))
    else if focused then Cue.Border(math.max(MinBorderPx, math.min(cfg.borderPx, MaxBorderPx)), cfg.colour)
    else Cue.NoCue

  /** `#rrggbb` of an opaque colour (the config spelling). */
  def hex(c: Colour): String = f"#${c.value & 0xffffff}%06x"

  private val HexColour = "#([0-9a-fA-F]{6})".r

  /** `#rrggbb` → an opaque colour; anything else `None`. */
  def parseColour(s: String): Option[Colour] = s match
    case HexColour(h) => Some(Colour.argb(0xff000000L | java.lang.Long.parseLong(h, 16)))
    case _            => None

  /** `c` moved `strength` percent towards black; alpha kept. */
  def shade(c: Colour, strength: Int): Colour =
    val s = math.max(0, math.min(strength, 100))
    val v = c.value
    def ch(shift: Int): Int = (((v >>> shift) & 0xff) * (100 - s) + 50) / 100
    Colour.argb(((v & 0xff000000).toLong & 0xffffffffL) | (ch(16) << 16).toLong | (ch(8) << 8).toLong | ch(0).toLong)

  // ── Config ──────────────────────────────────────────────────────────

  /**
   * `focus` of the (layered) config, plus one warning per dropped or clamped
   * value. Never throws; a missing or null key is the default, not a warning.
   */
  def parse(json: String): (Config, List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          top.get("focus") match
            case None | Some(Json.Null) => (default, Nil)
            case Some(Json.Obj(fields)) => parseFields(fields)
            case Some(j) => (default, List(s"config: focus ${Json.show(j)} is not an object; ignored"))
        case _ => (default, List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (default, List(s"config: invalid JSON (${e.getMessage}); ignored"))

  private def parseFields(fields: Map[String, Json]): (Config, List[String]) =
    val warnings = List.newBuilder[String]
    val indicator = fields.get("indicator") match
      case None | Some(Json.Null) => default.indicator
      case Some(Json.Str(s)) if Indicator.parse(s).isDefined => Indicator.parse(s).get
      case Some(j) =>
        warnings += s"config: focus.indicator ${Json.show(j)} is not auto|off; ignored"
        default.indicator
    def int(key: String, lo: Int, hi: Int, dflt: Int): Int = fields.get(key) match
      case None | Some(Json.Null) => dflt
      case Some(Json.Num(n)) if n.isWhole =>
        if n < lo then
          warnings += s"config: focus.$key $n is below $lo; clamped to $lo"
          lo
        else if n > hi then
          warnings += s"config: focus.$key $n is above $hi; clamped to $hi"
          hi
        else n.toInt
      case Some(j) =>
        warnings += s"config: focus.$key ${Json.show(j)} is not an integer in $lo..$hi; ignored"
        dflt
    val borderPx = int("borderPx", MinBorderPx, MaxBorderPx, DefaultBorderPx)
    val shade = int("shade", 0, 100, DefaultShade)
    val colour = fields.get("colour") match
      case None | Some(Json.Null) => default.colour
      case Some(Json.Str(s)) if parseColour(s).isDefined => parseColour(s).get
      case Some(j) =>
        warnings += s"config: focus.colour ${Json.show(j)} is not #rrggbb; ignored"
        default.colour
    fields.keySet.diff(Set("indicator", "borderPx", "shade", "colour")).toList.sorted.foreach(k =>
      warnings += s"config: focus.$k is not a focus key; ignored")
    (Config(indicator, borderPx, shade, colour), warnings.result())

  def logLine(c: Config): String =
    val ind = c.indicator match
      case Indicator.Auto => "auto"
      case Indicator.Off  => "off"
    s"[compositor] config: focus indicator $ind, border ${c.borderPx} px, shade ${c.shade}%, colour ${hex(c.colour)}"

  // ── Border geometry ─────────────────────────────────────────────────

  /** Widest and tallest window the border is laid out for; larger sizes are clamped. */
  val MaxSide: Int = 1 << 16

  /**
   * The border of a `w × h` window, `px` wide, inside the window, as
   * top, bottom, left and right rects (window-local; empty ones dropped).
   * The rects tile the band `{(x, y) | x < px ∨ x ≥ w − px ∨ y < px ∨ y ≥ h − px}`
   * exactly — no overlap, no gap — also when the window is smaller than
   * twice the border (then it is all border).
   */
  def borderRects(w: Int, h: Int, px: Int): Vector[Rect] =
    val ww = math.max(0, math.min(w, MaxSide))
    val hh = math.max(0, math.min(h, MaxSide))
    val p = math.max(0, px)
    if ww == 0 || hh == 0 || p == 0 then Vector.empty
    else
      val top = math.min(p, hh / 2 + hh % 2)
      val bottom = math.min(p, hh - top)
      val left = math.min(p, ww / 2 + ww % 2)
      val right = math.min(p, ww - left)
      val midH = hh - top - bottom
      Vector(
        Rect(0, 0, ww, top),
        Rect(0, hh - bottom, ww, bottom),
        Rect(0, top, left, midH),
        Rect(ww - right, top, right, midH)
      ).filter(r => r.w > 0 && r.h > 0)

  // ── Which window is focused ─────────────────────────────────────────

  /**
   * The window the cues treat as focused: the activated toplevel when it is
   * mapped, not minimized, on its output's visible workspace and the session
   * is not locked. `None` → no window has the border, every bar is shaded.
   */
  def focused(state: CompositorState, activated: Option[WindowId]): Option[WindowId] =
    if state.locked then None
    else
      activated.filter { id =>
        state.findWindow(id).exists { (o, ws) =>
          val out = state.outputs(o)
          out.activeWorkspace == ws && out.workspaces(ws).windows.get(id).exists(_.shown)
        }
      }

  /** Whether `w` may carry a border at all: fullscreen windows never do. */
  def borderable(w: WindowState): Boolean = w.shown && !w.fullscreen

  /** The shown windows on every output's active workspace: what is on screen. */
  def visibleCount(state: CompositorState): Int =
    state.outputs.values.iterator.map { out =>
      val ws = out.workspaces(out.activeWorkspace).windows
      ws.ordered.iterator.flatMap(ws.get).count(_.shown)
    }.sum

  /** Exactly one window on screen → no cue for it. */
  def alone(state: CompositorState): Boolean = visibleCount(state) == 1
