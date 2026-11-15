package core.panel

import core.geometry.{Point, Size}
import core.widget.{CellFont, Colour, Controls, Draw, Style, TextField, WidgetInput}

/** One row of the configuration popup, top to bottom. */
enum ConfigRow:
  case Edge, Thickness, Layer, Exclusive, Autohide, ClockFormat, SensorPoll, Apply, Ssid, Connect, Forget, Airplane

/** How a row edits: cycles through values, flips, takes typed text, or acts. */
enum RowKind:
  case Choice, Toggle, Text, Action

/**
 * The popup's state: the config being edited (a copy — the bar keeps
 * running on its own until [[PopupEffect.Apply]]), the selected row, the
 * open text field if a text row is being edited, the network rows' SSID and
 * airplane flag, and one status line.
 */
final case class ConfigPopupState(
  draft:    StrutConfig,
  selected: Int = 0,
  editing:  Option[TextField] = None,
  ssid:     String = "",
  airplane: Boolean = false,
  message:  String = ""
)

/** What an input asks the shell to do. */
enum PopupEffect:
  /** Swap `cfg` in for the running config and persist it. */
  case Apply(cfg: StrutConfig)
  case Close
  /** A network action (design §9: `nmcli` subprocesses, in the popup, out of the bar's read path). */
  case Run(argv: List[String])

/**
 * The settings popup as a pure state machine over [[WidgetInput]] plus its
 * draw list. Keyboard first: `Up`/`Down` select, `Return` (or `Left`/`Right`
 * on a choice or toggle) edits, `Return` in a text field commits after
 * validation, `Escape` cancels the edit or closes the popup. A click on a
 * row selects it and acts as `Return`.
 */
object ConfigPopup:

  val Font: CellFont = Clock.Font
  val Pad: Int       = 8
  /** Fixed width: an edit never changes the surface size, so typing never reopens it. */
  val Columns: Int   = 34
  private val LabelCols = 12

  private val Background = Colour.argb(0xF01E1E2EL)
  /** Off every colour the headless pixel checks count, off [[DetailPopup.Border]] and off `Workspaces.ActiveFg` (f9 e2 af), so the check can tell the two apart. */
  val Border: Colour    = Colour.argb(0xFF94E2D5L)
  private val Fg        = Colour.argb(0xFFA6E3A1L)
  private val Selected  = Colour.argb(0xFF313244L)
  private val Cursor    = Colour.argb(0xFF94E2D5L)
  private val MessageFg = Colour.argb(0xFFF38BA8L)

  val Rows: Vector[ConfigRow] = ConfigRow.values.toVector

  def kind(r: ConfigRow): RowKind = r match
    case ConfigRow.Edge | ConfigRow.Layer                                  => RowKind.Choice
    case ConfigRow.Exclusive | ConfigRow.Autohide | ConfigRow.Airplane     => RowKind.Toggle
    case ConfigRow.Thickness | ConfigRow.ClockFormat | ConfigRow.SensorPoll | ConfigRow.Ssid => RowKind.Text
    case ConfigRow.Apply | ConfigRow.Connect | ConfigRow.Forget            => RowKind.Action

  def label(r: ConfigRow): String = r match
    case ConfigRow.Edge        => "edge"
    case ConfigRow.Thickness   => "thickness"
    case ConfigRow.Layer       => "layer"
    case ConfigRow.Exclusive   => "exclusive"
    case ConfigRow.Autohide    => "autohide"
    case ConfigRow.ClockFormat => "clock"
    case ConfigRow.SensorPoll  => "poll ms"
    case ConfigRow.Apply       => "apply"
    case ConfigRow.Ssid        => "wifi ssid"
    case ConfigRow.Connect     => "connect"
    case ConfigRow.Forget      => "forget"
    case ConfigRow.Airplane    => "airplane"

  def open(cfg: StrutConfig): ConfigPopupState = ConfigPopupState(cfg)

  def row(s: ConfigPopupState): ConfigRow = Rows(s.selected)

  /** The text a text row edits, as the field opens on it. */
  def text(s: ConfigPopupState, r: ConfigRow): String = r match
    case ConfigRow.Thickness   => s.draft.panel.thickness.toString
    case ConfigRow.ClockFormat => s.draft.clockFormat.show
    case ConfigRow.SensorPoll  => s.draft.sensorPollMs.toString
    case ConfigRow.Ssid        => s.ssid
    case _                     => ""

  /** A row's value column. */
  def value(s: ConfigPopupState, r: ConfigRow): String = r match
    case ConfigRow.Edge      => Controls.choice(core.panel.Edge.name(s.draft.panel.edge))
    case ConfigRow.Layer     => Controls.choice(PanelLayer.name(s.draft.panel.layer))
    case ConfigRow.Exclusive => Controls.toggle(s.draft.panel.exclusive)
    case ConfigRow.Autohide  => Controls.toggle(s.draft.autohide)
    case ConfigRow.Airplane  => Controls.toggle(s.airplane)
    case ConfigRow.Apply     => Controls.button("save")
    case ConfigRow.Connect | ConfigRow.Forget => Controls.button(if s.ssid.isEmpty then "no ssid" else s.ssid)
    case other               => text(s, other)

  /** The `nmcli` argv of each network action (design §9, `config-widget-scope`). */
  def connectArgv(ssid: String): List[String] = List("nmcli", "device", "wifi", "connect", ssid)
  def forgetArgv(ssid: String): List[String]  = List("nmcli", "connection", "delete", "id", ssid)
  def airplaneArgv(on: Boolean): List[String] = List("nmcli", "radio", "all", if on then "off" else "on")

  private def cycle[A](all: Array[A], a: A, step: Int): A =
    all(Math.floorMod(all.indexOf(a) + step, all.length))

  /** A choice or toggle row moved by `step` (±1); `None` for rows that do not cycle. */
  private def shift(s: ConfigPopupState, r: ConfigRow, step: Int): Option[(ConfigPopupState, Option[PopupEffect])] =
    val p = s.draft.panel
    def panel(next: PanelConfig) = Some((s.copy(draft = s.draft.copy(panel = next), message = ""), None))
    r match
      case ConfigRow.Edge      => panel(p.copy(edge = cycle(core.panel.Edge.values, p.edge, step)))
      case ConfigRow.Layer     => panel(p.copy(layer = cycle(PanelLayer.values, p.layer, step)))
      case ConfigRow.Exclusive => panel(p.copy(exclusive = !p.exclusive))
      case ConfigRow.Autohide  => Some((s.copy(draft = s.draft.copy(autohide = !s.draft.autohide), message = ""), None))
      case ConfigRow.Airplane  =>
        val on = !s.airplane
        Some((s.copy(airplane = on, message = ""), Some(PopupEffect.Run(airplaneArgv(on)))))
      case _ => None

  /** `Return` (or a click) on the selected row. */
  def activate(s: ConfigPopupState): (ConfigPopupState, Option[PopupEffect]) =
    val r = row(s)
    kind(r) match
      case RowKind.Choice | RowKind.Toggle => shift(s, r, 1).getOrElse((s, None))
      case RowKind.Text   => (s.copy(editing = Some(TextField.atEnd(text(s, r))), message = ""), None)
      case RowKind.Action => r match
        case ConfigRow.Apply => (s.copy(message = "applied"), Some(PopupEffect.Apply(s.draft)))
        case _ if s.ssid.isEmpty => (s.copy(message = "set a wifi ssid first"), None)
        case ConfigRow.Connect => (s.copy(message = s"connecting ${s.ssid}"), Some(PopupEffect.Run(connectArgv(s.ssid))))
        case _ => (s.copy(message = s"forgetting ${s.ssid}"), Some(PopupEffect.Run(forgetArgv(s.ssid))))

  private def positive(t: String, what: String): Either[String, Int] =
    t.trim.toIntOption.filter(_ > 0).toRight(s"$what must be a positive integer")

  /**
   * A text row's committed value into the state, validated as
   * [[StrutConfig.parse]] validates the same key; `Left` keeps the field
   * open with the reason as the status line.
   */
  def commit(s: ConfigPopupState, r: ConfigRow, t: String): Either[String, ConfigPopupState] =
    val d = s.draft
    r match
      case ConfigRow.Thickness =>
        positive(t, "thickness").map(n =>
          s.copy(draft = d.copy(panel = d.panel.copy(thickness = n), stripPx = math.min(d.stripPx, n))))
      case ConfigRow.SensorPoll  => positive(t, "poll ms").map(n => s.copy(draft = d.copy(sensorPollMs = n)))
      case ConfigRow.ClockFormat => core.panel.ClockFormat.parse(t).map(f => s.copy(draft = d.copy(clockFormat = f)))
      case ConfigRow.Ssid        => Right(s.copy(ssid = t.trim))
      case _                     => Right(s)

  def handle(s: ConfigPopupState, in: WidgetInput): (ConfigPopupState, Option[PopupEffect]) =
    s.editing match
      case Some(field) => in match
        case WidgetInput.Cancel => (s.copy(editing = None, message = ""), None)
        case WidgetInput.Submit =>
          commit(s, row(s), field.buffer) match
            case Right(next) => (next.copy(editing = None, message = ""), None)
            case Left(why)   => (s.copy(message = why), None)
        case WidgetInput.Up | WidgetInput.Down => (s, None)
        case other => (s.copy(editing = Some(field.handle(other))), None)
      case None => in match
        case WidgetInput.Cancel => (s, Some(PopupEffect.Close))
        case WidgetInput.Up     => (s.copy(selected = math.max(0, s.selected - 1)), None)
        case WidgetInput.Down   => (s.copy(selected = math.min(Rows.length - 1, s.selected + 1)), None)
        case WidgetInput.Submit => activate(s)
        case WidgetInput.Left   => shift(s, row(s), -1).getOrElse((s, None))
        case WidgetInput.Right  => shift(s, row(s), 1).getOrElse((s, None))
        case _                  => (s, None)

  /** The row under popup-local `p`; `None` on the padding, the status line or outside. */
  def rowAt(p: Point): Option[Int] =
    if p.x < 0 || p.x >= size.w then None
    else Controls.listRowAt(p.y - Pad, Font.h, Rows.length)

  /** A click at popup-local `p`: select the row under it and act as `Return`; elsewhere nothing. A click ends an open edit unsaved. */
  def click(s: ConfigPopupState, p: Point): (ConfigPopupState, Option[PopupEffect]) =
    rowAt(p) match
      case Some(i) => activate(s.copy(selected = i, editing = None))
      case None    => (s, None)

  /** Every row plus the status line, [[Columns]] wide, [[Pad]] all round. */
  val size: Size = Size(Columns * Font.w + 2 * Pad, (Rows.length + 1) * Font.h + 2 * Pad)

  def draws(s: ConfigPopupState): Vector[Draw] =
    val style = Style(Fg)
    val rows = Rows.zipWithIndex.map { (r, i) =>
      val name = Draw.Text(0, 0, label(r).padTo(LabelCols, ' '), style)
      s.editing.filter(_ => i == s.selected) match
        case Some(f) =>
          val (_, field) = Controls.textField(f, Columns - LabelCols, Font, style, Cursor)
          name +: field.map(_.translate(LabelCols * Font.w, 0))
        case None => Vector(name, Draw.Text(LabelCols * Font.w, 0, value(s, r).take(Columns - LabelCols), style))
    }
    val (_, list) = Controls.list(rows, s.selected, Columns * Font.w, Font.h, Selected)
    Vector(
      Draw.Rect(0, 0, size.w, size.h, Border),
      Draw.Rect(1, 1, size.w - 2, size.h - 2, Background)
    ) ++ list.map(_.translate(Pad, Pad)) :+
      Draw.Text(Pad, Pad + Rows.length * Font.h, s.message.take(Columns), Style(MessageFg))

  /**
   * The panel-surface requests `next` needs when it replaces `prev`: `None`
   * when no placement field changed, else the anchor, size and exclusive
   * zone of `next` — the same [[Panel]] arithmetic the panel
   * starts with, at the thickness `visibility` asks for.
   */
  def replacement(prev: StrutConfig, next: StrutConfig, visibility: PanelVisibility): Option[PanelPlacement] =
    Option.when(prev.panel != next.panel || prev.stripPx != next.stripPx || prev.autohide != next.autohide) {
      val t = PanelVisibility.requestedThickness(visibility, next.panel, next.stripPx)
      PanelPlacement(
        Panel.anchorMask(next.panel.edge),
        Panel.requestedSize(next.panel.copy(thickness = t)),
        PanelVisibility.exclusiveZone(visibility, next.panel),
        next.panel.layer
      )
    }

/** The layer-surface requests of one panel placement (the config popup's apply). */
final case class PanelPlacement(anchor: Int, requested: Size, exclusive: Int, layer: PanelLayer)
