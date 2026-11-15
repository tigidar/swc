package core.windows

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.geometry.Rect
import core.output.OutputConfig.Json
import core.panel.Format
import core.state.{DecorationPref, WindowRule}
import core.widget.{CellFont, Colour, Draw, Icon, Icons, Style}

/**
 * Server-side decorations (`xdg-decoration`). Pure: the title
 * bar's layout, hit test, label, geometry clamps, buffer budget and redraw
 * coalescing. The shell (`compositor/Decorations.scala`) owns the protocol
 * objects and the scene nodes and rasters [[draws]] into one buffer per
 * decorated toplevel.
 *
 * The bar sits directly above the client's window geometry, as wide as it,
 * [[BarHeight]] tall: a 1 px border, the label (title and app id, both
 * client-supplied, so [[label]] sanitises them) and a close button at the
 * right end. Layouts give a decorated window its tile minus the bar
 * ([[inset]]).
 */
object Decoration:

  /** The `decorations` key: `off` (default: the global is not created) or `on`. */
  enum Mode:
    case Off, On

  object Mode:
    def parse(s: String): Option[Mode] = s match
      case "off" => Some(Off)
      case "on"  => Some(On)
      case _     => None

    def show(m: Mode): String = m match
      case Off => "off"
      case On  => "on"

  val default: Mode = Mode.Off

  /**
   * `decorations` of `/etc/swc/config.json` (after `overrides.json`), plus
   * one warning per dropped value. Never throws: invalid JSON gives the
   * default and one warning; a missing or null key is not a warning.
   */
  def parse(json: String): (Mode, List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          top.get("decorations") match
            case None | Some(Json.Null) => (default, Nil)
            case Some(Json.Str(s)) =>
              Mode.parse(s) match
                case Some(m) => (m, Nil)
                case None    => (default, List(s"config: decorations ${Json.show(Json.Str(s))} is not off|on; ignored"))
            case Some(j) => (default, List(s"config: decorations ${Json.show(j)} is not off|on; ignored"))
        case _ => (default, List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (default, List(s"config: invalid JSON (${e.getMessage}); ignored"))

  // ── Per-app mode ─────────────────────────────────────────────────────

  /** The xdg-decoration mode swc answers a toplevel with. */
  enum Wanted:
    case ServerSide, ClientSide

  /**
   * The mode for a toplevel with `appId` (empty when it has none yet). The
   * first rule that matches and has a `decorations` field wins; rules without
   * one are skipped. No such rule → `ServerSide`, the behaviour
   * under `on`. Under `off` there is no global and every window draws its own
   * decorations: `ClientSide`, whatever the rules say.
   */
  def modeFor(appId: String, rules: List[WindowRule], global: Mode): Wanted =
    global match
      case Mode.Off => Wanted.ClientSide
      case Mode.On =>
        rules.iterator.filter(_.decorations.isDefined).find(_.matches(appId)).flatMap(_.decorations) match
          case Some(DecorationPref.Client) => Wanted.ClientSide
          case Some(DecorationPref.Server) | None => Wanted.ServerSide

  /** `xdg-decoration`'s mode value: 1 client_side, 2 server_side. */
  def protocolMode(w: Wanted): Int = w match
    case Wanted.ClientSide => 1
    case Wanted.ServerSide => 2

  /** Under `off`, one line when some rule sets `decorations` (the field has nothing to act on). */
  def ignoredRulesLine(global: Mode, rules: List[WindowRule]): Option[String] =
    val n = rules.count(_.decorations.isDefined)
    Option.when(global == Mode.Off && n > 0)(
      s"[compositor] config: decorations off; $n windowRules decorations field(s) ignored")

  /** The start-up log line. */
  def logLine(m: Mode): String = m match
    case Mode.Off => "[compositor] config: decorations off (zxdg_decoration_manager_v1 not created)"
    case Mode.On  => "[compositor] config: decorations on (zxdg_decoration_manager_v1 created, server-side for every toplevel that asks)"

  // ── reload-config ───────────────────────────────────────────────────

  /**
   * What the shell does when `reload-config` loads `decorations`. wlroots
   * 0.19 has no manager destroy short of the display, so the global, once
   * created, stays; `off` is then every decoration answered `client_side`.
   */
  enum Reload:
    /** `off` → `on`, no global yet: create it; toplevels that bind it from then on follow [[modeFor]]. */
    case CreateGlobal
    /** `off` → `on` with the global kept from an earlier `on`: every decoration re-decided by window rule. */
    case ReDecideByRule
    /** `on` → `off`: the global stays; every decoration (existing and future) `client_side`, bars dropped. */
    case ReDecideClientSide
    /** Same mode as running. */
    case Unchanged

  /** The transition from `running` to `loaded`, given whether the global exists. */
  def reload(running: Mode, loaded: Mode, globalExists: Boolean): Reload =
    (running, loaded) match
      case (Mode.Off, Mode.On) => if globalExists then Reload.ReDecideByRule else Reload.CreateGlobal
      case (Mode.On, Mode.Off) => Reload.ReDecideClientSide
      case _                   => Reload.Unchanged

  /** The reload's log line for an applied transition; `None` when nothing changed. */
  def reloadLine(r: Reload): Option[String] = r match
    case Reload.CreateGlobal =>
      Some("[compositor] config: decorations on (reload-config): zxdg_decoration_manager_v1 created; toplevels that bind it from now on get server-side bars per windowRules")
    case Reload.ReDecideByRule =>
      Some("[compositor] config: decorations on (reload-config): zxdg_decoration_manager_v1 kept; every decoration re-decided by windowRules")
    case Reload.ReDecideClientSide =>
      Some("[compositor] config: decorations off (reload-config): zxdg_decoration_manager_v1 kept (wlroots has no destroy); every decoration client_side, bars dropped")
    case Reload.Unchanged => None

  // ── Metrics ─────────────────────────────────────────────────────────

  /** The panel font (strut's and the launcher's): Spleen 16x32. */
  val Font: CellFont = CellFont.Spleen16x32

  val Border: Int = 1

  /** One text row and a border above and below. */
  val BarHeight: Int = Font.h + 2 * Border

  /** The close button: a square of the bar's inner height at the right end. */
  val ButtonSize: Int = Font.h

  /** Space between the left border and the label. */
  val TextPad: Int = 4

  /** Widest bar drawn; a wider window gets a bar this wide at its left edge. */
  val MaxBarWidth: Int = 16384

  /** One bar's buffer cap: `MaxBarWidth × BarHeight × 4` bytes. */
  val MaxBufferBytes: Long = MaxBarWidth.toLong * BarHeight * 4L

  /** Every bar's buffers together; a bar past it is not drawn. */
  val MaxTotalBytes: Long = 64L * 1024 * 1024

  /** Longest title and longest app id shown, in cells; longer ends in `...`. */
  val MaxLabelCells: Int = Format.MaxField

  val Background: Colour = Colour.argb(0xff2b303bL)
  val BorderColour: Colour = Colour.argb(0xff5b6170L)
  val TextColour: Colour = Colour.argb(0xffe0e0e0L)
  val CloseColour: Colour = Colour.argb(0xffe06c75L)

  // ── Geometry (Scala Native `Int` wraps silently: everything is clamped) ─

  private def clampInt(v: Long): Int =
    if v > Int.MaxValue then Int.MaxValue else if v < Int.MinValue then Int.MinValue else v.toInt

  /** A client-supplied width as a bar width: `[1, MaxBarWidth]`. */
  def barWidth(clientWidth: Int): Int = math.max(1, math.min(clientWidth, MaxBarWidth))

  /**
   * `w × h × 4`, in `Long`; a negative side counts as 0. Saturates at
   * `Long.MaxValue` (`Int.MaxValue² × 4` is past it).
   */
  def bufferBytes(w: Int, h: Int): Long =
    val px = math.max(0L, w.toLong) * math.max(0L, h.toLong)
    if px > Long.MaxValue / 4 then Long.MaxValue else px * 4L

  /** Whether a `w × h` buffer may be allocated while `inUse` bytes of bars exist. */
  def bufferAllowed(w: Int, h: Int, inUse: Long): Boolean =
    val bytes = bufferBytes(w, h)
    w > 0 && h > 0 && bytes <= MaxBufferBytes && inUse >= 0 && inUse <= MaxTotalBytes - bytes

  /**
   * The client rect inside a decorated window's tile: the bar takes the top
   * [[BarHeight]] rows. Never narrower or shorter than 1 px, never wraps.
   */
  def inset(tile: Rect): Rect =
    val w = math.max(1, tile.w)
    val h = math.max(1, clampInt(tile.h.toLong - BarHeight))
    Rect(tile.x, clampInt(tile.y.toLong + BarHeight), w, h)

  /** The tile a decorated client rect occupies (bar included): the inverse of [[inset]] away from the clamps. */
  def outer(client: Rect): Rect =
    Rect(client.x, clampInt(client.y.toLong - BarHeight), client.w, clampInt(client.h.toLong + BarHeight))

  /** The close button in a bar `w` wide; `None` when the bar is too narrow to hold it. */
  def closeRect(w: Int): Option[Rect] =
    val bw = barWidth(w)
    Option.when(bw >= ButtonSize + 2 * Border)(Rect(bw - Border - ButtonSize, Border, ButtonSize, ButtonSize))

  // ── Hit test ────────────────────────────────────────────────────────

  enum Part:
    case Close, Title

  /** What a point in bar-local coordinates hits in a bar `w` wide; `None` outside the bar. */
  def hitTest(x: Double, y: Double, w: Int): Option[Part] =
    val bw = barWidth(w)
    if x.isNaN || y.isNaN || x < 0 || y < 0 || x >= bw || y >= BarHeight then None
    else
      val onClose = closeRect(bw).exists(r => x >= r.x && x < r.x + r.w && y >= r.y && y < r.y + r.h)
      Some(if onClose then Part.Close else Part.Title)

  // ── Label (untrusted text) ──────────────────────────────────────────

  /**
   * One client string as cells: control characters out ([[Format.sanitise]]),
   * each code point outside the BMP as `?` (the raster draws
   * one cell per `Char`), at most [[MaxLabelCells]] cells, ending in `...`
   * when cut.
   */
  def clean(raw: String): String =
    val kept = Format.sanitise(raw)
    var admissible = 0
    var i = 0
    while i < raw.length && admissible <= MaxLabelCells do
      val cp = raw.codePointAt(i)
      if !Format.isControl(cp) then admissible += 1
      i += Character.charCount(cp)
    val cells = StringBuilder()
    var j = 0
    while j < kept.length do
      val cp = kept.codePointAt(j)
      cells.append(if Character.isBmpCodePoint(cp) && !Character.isSurrogate(cp.toChar) then cp.toChar else '?')
      j += Character.charCount(cp)
    if admissible > MaxLabelCells then cells.take(MaxLabelCells - 3).toString + "..." else cells.toString

  /** `title — app_id`, each part [[clean]]ed; the app id shows which client drew the window. */
  def label(title: Option[String], appId: Option[String]): String =
    val t = title.map(clean).filter(_.nonEmpty)
    val a = appId.map(clean).filter(_.nonEmpty)
    (t, a) match
      case (Some(t), Some(a)) => s"$t [$a]"
      case (Some(t), None)    => t
      case (None, Some(a))    => s"[$a]"
      case (None, None)       => ""

  /** `s` cut to `columns` cells, ending in `...` when cut (or as many dots as fit). */
  def fit(s: String, columns: Int): String =
    if columns <= 0 then ""
    else if s.length <= columns then s
    else if columns <= 3 then "." * columns
    else s.take(columns - 3) + "..."

  // ── Draw ────────────────────────────────────────────────────────────

  /**
   * The bar's draw list for a bar `w` wide: background, 1 px border, the
   * label fitted between the left border and the close button, and the
   * close icon. Every command lies inside `(0, 0, barWidth(w), BarHeight)`.
   * `shade` > 0 is an unfocused window's bar, every colour moved
   * that many percent towards black ([[FocusCue.shade]]).
   */
  def draws(label: String, w: Int, shade: Int = 0): Vector[Draw] =
    val bw = barWidth(w)
    def c(colour: Colour): Colour = if shade > 0 then FocusCue.shade(colour, shade) else colour
    val borderColour = c(BorderColour)
    val out = Vector.newBuilder[Draw]
    out += Draw.Rect(0, 0, bw, BarHeight, c(Background))
    out += Draw.Rect(0, 0, bw, Border, borderColour)
    out += Draw.Rect(0, BarHeight - Border, bw, Border, borderColour)
    out += Draw.Rect(0, 0, Border, BarHeight, borderColour)
    out += Draw.Rect(bw - Border, 0, Border, BarHeight, borderColour)
    val close = closeRect(bw)
    val textX = Border + TextPad
    val textEnd = close.fold(bw - Border)(_.x)
    val text = fit(label, Font.columns(textEnd - textX))
    if text.nonEmpty then out += Draw.Text(textX, Border, text, Style(c(TextColour)))
    close.foreach { r =>
      val scale = Icon.scaleFor(Icons.Close, Font)
      val ix = r.x + (r.w - Icons.Close.w * scale) / 2
      val iy = r.y + (r.h - Icons.Close.h * scale) / 2
      out ++= Icon.draws(Icons.Close, ix, iy, scale, c(CloseColour))
    }
    out.result()

  // ── Redraw coalescing ───────────────────────────────────────────────

  /**
   * Bars whose label or width changed since the last frame. Marking is
   * idempotent, so any number of title changes between two frames costs
   * one redraw per window; the shell drains it in the output frame handler.
   */
  final case class Pending(ids: Set[WindowId]):
    def mark(id: WindowId): Pending = Pending(ids + id)
    def forget(id: WindowId): Pending = Pending(ids - id)
    def drain: (Set[WindowId], Pending) = (ids, Pending.empty)
    def isEmpty: Boolean = ids.isEmpty

  object Pending:
    val empty: Pending = Pending(Set.empty)
