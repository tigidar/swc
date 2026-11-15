package core.panel

import core.geometry.{Point, Rect, Size}
import swc.ipc.OutputStatusInfo
import core.plugin.{SlotTheme, Slot as PluginSlot}
import core.widget.{Axis, Colour, Draw, Icon, Icons, Placed, Slot, SlotLayout, Style}

/** What a pointer over the panel can hover or click — a workspace cell or a whole widget. */
enum PanelTarget:
  case Workspace(n: Int)
  case Title, Cpu, Thermal, Memory, Disk, Battery, Net, Clock
  /** Opens the configuration popup. */
  case Gear

object PanelTarget:
  private val names = Map(Title -> "title", Cpu -> "cpu", Thermal -> "thermal", Memory -> "memory",
    Disk -> "disk", Battery -> "battery", Net -> "net", Clock -> "clock", Gear -> "gear")

  /** `workspace:3`, `thermal`, …: the spelling of `strut --click` and of strut's click log. */
  def name(t: PanelTarget): String = t match
    case Workspace(n) => s"workspace:$n"
    case other        => names(other)

  def parse(s: String): Option[PanelTarget] =
    if s.startsWith("workspace:") then s.stripPrefix("workspace:").toIntOption.map(Workspace(_))
    else names.find(_._2 == s).map(_._1)

/**
 * Everything strut's panel widgets read: the clock's formatted text
 * ([[Clock.next]]) and the sensor widgets' compact text
 * ([[Thermal.compact]], [[Battery.compact]], [[Memory.compact]];
 * [[NetFormat.compact]]; `core.sys.cpu.CpuFormat.compact`). A
 * sensor field is `""` when the shell has not produced a reading yet
 * (start-up); once it has, it is never empty — a missing or malformed
 * source still renders text ("no reading" / "no battery" / "no link"), per
 * the R1 discipline.
 * `session` is the displayed output's compositor status (picked
 * by [[OutputSelector.select]]); `None` with no feed, and the workspace and
 * title slots are then omitted. `net`, `cpu` and `disk` are declared after
 * `session` so existing positional-argument call sites keep compiling.
 * `widgets` is the configured widget list — [[WidgetConfig.slot]]
 * reads the fields above per entry; declared last for the same reason.
 * `fields` is each wired family's format-substitution map
 * (`CpuFormat.fields`, `MemFormat.fields`), raw — [[Format.render]]
 * sanitises at substitution time; a kind absent has no fields yet.
 */
final case class PanelState(
  clock: String,
  thermal: String = "",
  memory: String = "",
  battery: String = "",
  session: Option[OutputStatusInfo] = None,
  net: String = "",
  cpu: String = "",
  disk: String = "",
  plugins: Vector[PluginView] = Vector.empty,
  widgets: List[WidgetEntry] = WidgetConfig.default,
  fields: Map[WidgetKind, Map[String, String]] = Map.empty
)

/**
 * One WASM plugin's slot as the panel sees it — its last good
 * decoded frame (`size`, `draws` in frame coordinates, see
 * `core.plugin.FrameDecoder`) or, while the plugin is failed or dead, the
 * `!<name>` placeholder ([[PluginView.placeholder]]).
 */
final case class PluginView(name: String, size: Size, draws: Vector[Draw], align: Align = Align.End)

object PluginView:
  /** Design §3: a failed plugin's slot shows `!<name>` in the theme's `error` slot. */
  def placeholder(name: String, align: Align = Align.End): PluginView =
    val text = s"!$name"
    PluginView(name, Clock.Font.textSize(text), Vector(Draw.Text(0, 0, text, Style(SlotTheme.Default(PluginSlot.Error)))), align)

/**
 * strut's panel as draw commands — flat background, a 2px accent
 * stripe on the edge facing the windows (so the panel's extent, and therefore
 * the exclusive zone, is visible at a glance), then the widget slots laid out
 * along the panel's long axis.
 */
object PanelView:

  private val Background = Colour.argb(0xF01E1E2EL) // near-black, slightly translucent
  private val Accent     = Colour.argb(0xFF89B4FAL) // blue accent along the inner edge
  private val Stripe     = 2

  /** What a slot is for hit-testing: the workspace slot splits into one target per cell. */
  private enum Tag:
    case Cells(o: OutputStatusInfo)
    case One(t: PanelTarget)
    /** A plugin slot; no click target (input to plugins comes later). */
    case Plugin(name: String)
    /** Defensive fallback for a [[kindTarget]] miss; every kind `widgetTagged` can reach is in that map. */
    case None

  /** The kinds `tagged` can still route a click to, by [[PanelTarget]]. */
  private val kindTarget: Map[WidgetKind, PanelTarget] = Map(
    WidgetKind.Cpu -> PanelTarget.Cpu, WidgetKind.Memory -> PanelTarget.Memory, WidgetKind.Disk -> PanelTarget.Disk,
    WidgetKind.Temperature -> PanelTarget.Thermal, WidgetKind.Battery -> PanelTarget.Battery,
    WidgetKind.Network -> PanelTarget.Net, WidgetKind.Clock -> PanelTarget.Clock
  )

  /**
   * `state.widgets`, each entry as its [[WidgetConfig.slot]]
   * (so the rendered slot is exactly the one [[WidgetConfig.slots]]
   * returns) paired with its click [[Tag]]. A kind with nothing to show
   * right now — `workspace` with no compositor feed, or an implemented
   * sensor kind before its first reading — is omitted outright (the earlier
   * "zero width" degrade was already an omission, not a
   * rendered-but-invisible slot; kept so slot/target counts do not change
   * under the panel's own default list). A kind outside
   * [[WidgetConfig.implementedKinds]] is always omitted here — its "zero
   * width, with a warning" is [[WidgetConfig.slots]]'s job, exercised
   * directly by `WidgetConfigSpec`, not the live bar's.
   */
  private def widgetTagged(state: PanelState): Vector[(Tag, Slot[PanelState])] =
    state.widgets.filter(_.enabled).toVector.flatMap { e =>
      e.kind match
        case WidgetKind.Workspace =>
          state.session.toVector.flatMap { o =>
            val title = Workspaces.title(o)
            Vector(Tag.Cells(o) -> WidgetConfig.slot(e)) ++
              Option.when(title.nonEmpty)(Tag.One(PanelTarget.Title) -> Slot[PanelState](_ => Workspaces.titleWidget(title), Align.Center))
          }
        case WidgetKind.Clock =>
          Vector(Tag.One(PanelTarget.Clock) -> WidgetConfig.slot(e))
        case k if WidgetConfig.implementedKinds.contains(k) =>
          if WidgetConfig.textOf(k, state).isEmpty then Vector.empty
          else Vector(kindTarget.get(k).map(Tag.One(_)).getOrElse(Tag.None) -> WidgetConfig.slot(e))
        case _ =>
          Vector.empty
    }

  /**
   * The gear that opens the configuration popup, first on the
   * panel, in its own colour, off the clock's cd d6 f4 that the headless
   * run-counting checks count. A bitmap gear ([[Icons.Gear]]),
   * not the `¤` (Latin-1 0xA4) glyph the pixfont Spleen face stood in for —
   * icons scale with the panel instead of depending on which glyphs a
   * pixfont face happens to have.
   */
  val GearFg: Colour = Colour.argb(0xFFFAB387L)
  private val GearScale: Int = Icon.scaleFor(Icons.Gear, Clock.Font)
  private val GearSize: Size = Size(Icons.Gear.w * GearScale, Icons.Gear.h * GearScale)
  private val gearSlot: Slot[PanelState] =
    Slot(_ => (GearSize, Icon.draws(Icons.Gear, 0, 0, GearScale, GearFg)), Align.Start)

  /**
   * A plugin slot always sits just before the clock, whatever
   * `state.widgets` otherwise orders — the clock entry (if enabled) is
   * pulled to the very end, same place it held before `widgets` was configurable, and the
   * plugins slot in ahead of it.
   */
  private def tagged(state: PanelState): Vector[(Tag, Slot[PanelState])] =
    val (rest, clock) = widgetTagged(state).partition {
      case (Tag.One(PanelTarget.Clock), _) => false
      case _                               => true
    }
    Vector(Tag.One(PanelTarget.Gear) -> gearSlot) ++
      rest ++
      state.plugins.map(p => Tag.Plugin(p.name) -> pluginSlot(p)) ++
      clock

  /** One cell of gap after a plugin's frame, as the sensors' two trailing spaces; a zero-width frame takes no room at all. */
  private val PluginGap = Clock.Font.w

  private def pluginSlot(p: PluginView): Slot[PanelState] =
    val size = if p.size.w <= 0 then Size(0, p.size.h) else Size(p.size.w + PluginGap, p.size.h)
    Slot(_ => (size, p.draws), p.align)

  /**
   * The panel's widgets: the gear, then `state.widgets` in
   * configured order ([[WidgetConfig.slots]]; a kind outside
   * [[WidgetConfig.implementedKinds]] renders zero width), then the WASM
   * plugins.
   */
  def slots(state: PanelState): Vector[Slot[PanelState]] = tagged(state).map(_._2)

  def axis(edge: Edge): Axis = if edge.isHorizontal then Axis.Horizontal else Axis.Vertical

  def place(edge: Edge, buf: Size, state: PanelState): Vector[Placed] =
    SlotLayout.place(slots(state), state, axis(edge), buf)

  /**
   * The stripe is painted last, on top of the widgets, not between the
   * background and them: a widget's glyphs span the panel's full thickness
   * (e.g. Spleen 16x32 at the default 32 px thickness), so a descender
   * (`p`, `g`, `q`, …) can reach the stripe's own rows — a real interface
   * name (the network widget's `enp...` text) hits this where the clock's
   * fixed `%H:%M` glyphs never did. Painting the stripe last keeps it a
   * solid, uninterrupted edge indicator regardless of widget content.
   */
  def draws(edge: Edge, buf: Size, state: PanelState, hover: Option[PanelTarget] = None): Vector[Draw] =
    val stripe = edge match
      case Edge.Top    => Draw.Rect(0, buf.h - Stripe, buf.w, Stripe, Accent)
      case Edge.Bottom => Draw.Rect(0, 0, buf.w, Stripe, Accent)
      case Edge.Left   => Draw.Rect(buf.w - Stripe, 0, Stripe, buf.h, Accent)
      case Edge.Right  => Draw.Rect(0, 0, Stripe, buf.h, Accent)
    val highlight = hover.flatMap(rectOf(targets(edge, buf, state), _)).map(r => Draw.Rect(r.x, r.y, r.w, r.h, HoverBg))
    (Vector(Draw.Rect(0, 0, buf.w, buf.h, Background)) ++ highlight ++
      SlotLayout.draws(place(edge, buf, state))) :+ stripe

  // ── Click targets, hit-testing, hover ───────────────────────────────

  /** Behind the hovered target's glyphs; off every colour the headless pixel checks count. */
  val HoverBg: Colour = Colour.argb(0xFF313244L)

  /**
   * Every click target with its rectangle in buffer coordinates: one per
   * workspace cell ([[Workspaces.cellRects]] offset by the indicator's slot),
   * one per other slot. Disjoint whenever the slots do not overlap.
   */
  def targets(edge: Edge, buf: Size, state: PanelState): Vector[(PanelTarget, Rect)] =
    val ts = tagged(state)
    SlotLayout.place(ts.map(_._2), state, axis(edge), buf).flatMap { p =>
      ts(p.index)._1 match
        case Tag.One(t) => Vector(t -> p.rect)
        case Tag.Plugin(_) | Tag.None => Vector.empty
        case Tag.Cells(o) =>
          Workspaces.cellRects(o).map((n, r) => PanelTarget.Workspace(n) -> Rect(r.x + p.rect.x, r.y + p.rect.y, r.w, r.h))
    }

  /**
   * The buffer rectangle of plugin `name`'s slot (frame plus its
   * gap), the only region a re-render of that plugin repaints while its size
   * is unchanged. `None` when the plugin has no slot on the panel.
   */
  def pluginRect(edge: Edge, buf: Size, state: PanelState, name: String): Option[Rect] =
    val ts = tagged(state)
    SlotLayout.place(ts.map(_._2), state, axis(edge), buf).collectFirst {
      case p if ts(p.index)._1 == Tag.Plugin(name) => p.rect
    }

  /** The target under `p`; total, `None` off every target, the first wins over overlapping ones. */
  def hit(targets: Vector[(PanelTarget, Rect)], p: Point): Option[PanelTarget] =
    targets.find(_._2.contains(p)).map(_._1)

  def rectOf(targets: Vector[(PanelTarget, Rect)], t: PanelTarget): Option[Rect] =
    targets.find(_._1 == t).map(_._2)

  /**
   * The buffer region a hover change from `from` to `to` repaints: the
   * bounding box of both targets' rectangles, `None` when neither is on the
   * panel (or nothing changed) — so moving across a target repaints that
   * widget alone, never the whole panel.
   */
  def hoverDamage(edge: Edge, buf: Size, state: PanelState, from: Option[PanelTarget], to: Option[PanelTarget]): Option[Rect] =
    if from == to then None
    else
      val ts = targets(edge, buf, state)
      (from.toVector ++ to.toVector).flatMap(rectOf(ts, _)).reduceOption((a, b) => a.union(b))
