package core.panel

import core.geometry.Size
import swc.ipc.OutputStatusInfo
import core.output.OutputConfig.Json
import core.widget.{Align, Draw, Slot}

/**
 * One `widgets[]` entry: which family to show, where, and how.
 * `intervalMs` overrides the family's own poll cadence, floored by
 * [[WidgetKind.minIntervalMs]]; `format` overrides the family's compact
 * text with a [[Format]] template over that family's `fields`.
 */
final case class WidgetEntry(
  kind:       WidgetKind,
  enabled:    Boolean        = true,
  align:      Align          = Align.End,
  format:     Option[String] = None,
  intervalMs: Option[Int]    = None
)

/**
 * The widget families the system-data inventory names
 * (design §4): the two
 * pre-existing ones (`clock`, `workspace`), the sensor
 * three (`memory`, `temperature` — the existing `Thermal`/`Battery`/
 * `Memory` panel widgets), `network`, and the fourteen
 * `system-data-inventory` families.
 */
enum WidgetKind:
  case Workspace, Clock, Cpu, CpuFreq, Memory, Disk, DiskIo, Pressure, Hwmon, Power, Battery,
    Temperature, Backlight, Locks, Display, Radio, Network, NetIo, Audio, Usb, System

object WidgetKind:

  private val names = Map(
    Workspace -> "workspace", Clock -> "clock", Cpu -> "cpu", CpuFreq -> "cpufreq",
    Memory -> "memory", Disk -> "disk", DiskIo -> "diskio", Pressure -> "pressure",
    Hwmon -> "hwmon", Power -> "power", Battery -> "battery", Temperature -> "temperature",
    Backlight -> "backlight", Locks -> "locks", Display -> "display", Radio -> "radio",
    Network -> "network", NetIo -> "netio", Audio -> "audio", Usb -> "usb", System -> "system"
  )

  def parse(s: String): Option[WidgetKind] = names.find(_._2 == s).map(_._1)

  def name(k: WidgetKind): String = names(k)

  /**
   * Each family's own minimum poll interval, where one is documented
   * (the system-data-inventory design table's "Poll" column, or — for
   * `locks` — its own 250 ms). A kind absent here (the
   * pre-existing `workspace`/`clock`/`temperature`/`battery`/`network`,
   * already governed by `StrutConfig.sensorPollMs`) is never clamped.
   * Choice (no family ticket fixes these as config-level
   * minimums): carried here rather than re-derived from each reader's
   * internal `tickMs` bookkeeping constant, which is a rate-computation
   * assumption, not a safety floor.
   */
  val minIntervalMs: Map[WidgetKind, Int] = Map(
    Cpu -> 1000, CpuFreq -> 2000, Memory -> 2000, Disk -> 30000, DiskIo -> 2000,
    Pressure -> 2000, Hwmon -> 5000, Power -> 5000, Backlight -> 1000, Locks -> 250,
    Display -> 5000, Radio -> 2000, NetIo -> 2000, Audio -> 2000, Usb -> 2000, System -> 1000
  )

  /**
   * Format-string substitution keys per kind, mirroring each family's own
   * `fields` map (`core.sys.<family>.<Family>Format.fields`): `CpuFormat`,
   * `CpuFreqFormat`, `MemFormat`, `DiskFormat`, `DiskIoFormat`, `PsiFormat`,
   * `HwmonFormat`, `PowerFormat`, `LightFormat` (split between `backlight`'s
   * `pct` and `locks`' `caps`/`num` — one family, two kinds, Choice), `DrmFormat`,
   * `RadioFormat`, `NetIoFormat`, `DevFormat` (split between `audio`'s
   * `playing` and `usb`'s `usb`), `SystemFormat`. A kind absent here (the
   * pre-existing kinds, which predate format strings) has no known field:
   * every placeholder on it is unknown, warned, and the entry falls back to
   * its default format.
   */
  val fields: Map[WidgetKind, Set[String]] = Map(
    Cpu -> Set("usage", "load1", "load5", "load15", "tasks", "running"),
    CpuFreq -> Set("ghz", "max_ghz", "governor"),
    Memory -> Set("used", "total", "pct", "swap_used", "swap_total"),
    Disk -> Set("pct", "used", "size", "avail"),
    DiskIo -> Set("read", "write", "busy"),
    Pressure -> Set("cpu", "memory", "io"),
    Hwmon -> Set("fan", "fans"),
    Power -> Set("ac", "watts", "left"),
    Backlight -> Set("pct"),
    Locks -> Set("caps", "num"),
    Display -> Set("count", "primary", "mode"),
    Radio -> Set("airplane", "wifi", "bt"),
    NetIo -> Set("rx", "tx", "iface"),
    Audio -> Set("playing"),
    Usb -> Set("usb"),
    System -> Set("uptime", "host", "kernel", "os", "model")
  )

  /**
   * The template a kind renders with when its entry sets no
   * `format` (or sets one that [[WidgetConfig.validate]] rejects). A kind
   * absent here draws its family's compact text.
   */
  val defaultFormat: Map[WidgetKind, String] = Map(
    Cpu    -> "cpu: {usage}%",
    Memory -> "mem: {used} / {total}"
  )

/**
 * Minimal `{field}` substitution (owner: "keep it
 * simple for now"): no conditionals, no padding, no arithmetic. Pure and
 * total.
 *
 * Threat model: the template comes from a config file (the
 * user's, or NixOS's) and is length-capped at parse time
 * ([[MaxTemplate]]); the field values come from the kernel and the network
 * (`host`, `kernel`, `iface`, SSID-like strings) and are untrusted. The
 * rendered string is data only — it goes to `Draw.Text` and nowhere else
 * (no process, shell, C format string, file path, JSON or log line;
 * `FormatSinkSpec` greps the call sites). Substitution is a single pass
 * over the template's own tokens, so a value containing `{x}` is never
 * re-expanded, and every value is [[sanitise]]d first.
 */
object Format:

  /** Longest template accepted at parse time, in chars; longer falls back to the kind's default format. */
  val MaxTemplate: Int = 256

  /** Longest field value substituted, in code points (one font cell each); the rest is cut. */
  val MaxField: Int = 64

  private enum Token:
    case Lit(s: String)
    case Field(name: String)

  private def isNameChar(c: Char): Boolean = c.isLetterOrDigit || c == '_'

  /**
   * One left-to-right pass: `{{` and `}}` are literal braces; `{name}`
   * (`name` one or more of letter, digit, `_`) is a field; any other `{`
   * or `}` is itself, literally. Linear: a scan for `name` stops at the
   * first non-name char, and `{` is one, so no char is scanned twice by
   * two different `{`s.
   */
  private def tokens(template: String): Vector[Token] =
    val out = Vector.newBuilder[Token]
    val lit = StringBuilder()
    def flush(): Unit = if lit.nonEmpty then { out += Token.Lit(lit.toString); lit.clear() }
    val n = template.length
    var i = 0
    while i < n do
      val c = template(i)
      if c == '{' && i + 1 < n && template(i + 1) == '{' then { lit.append('{'); i += 2 }
      else if c == '}' && i + 1 < n && template(i + 1) == '}' then { lit.append('}'); i += 2 }
      else if c == '{' then
        var j = i + 1
        while j < n && isNameChar(template(j)) do j += 1
        if j > i + 1 && j < n && template(j) == '}' then
          flush()
          out += Token.Field(template.substring(i + 1, j))
          i = j + 1
        else { lit.append('{'); i += 1 }
      else { lit.append(c); i += 1 }
    flush()
    out.result()

  /** Alias of [[core.text.Sanitize.isControl]] — `Decoration.scala` names it outside `core.panel`. */
  def isControl(cp: Int): Boolean = core.text.Sanitize.isControl(cp)

  /** [[core.text.Sanitize.isControl]] out, then at most [[MaxField]] code points. */
  def sanitise(value: String): String =
    val sb    = StringBuilder()
    var i     = 0
    var cells = 0
    while i < value.length && cells < MaxField do
      val cp = value.codePointAt(i)
      if !isControl(cp) then
        sb.appendAll(Character.toChars(cp))
        cells += 1
      i += Character.charCount(cp)
    sb.toString

  /** `{field}` → its [[sanitise]]d value; a field with no value renders as `{field}`, literally; `{{`/`}}` → one brace. */
  def render(template: String, fields: Map[String, String]): String =
    val sb = StringBuilder()
    tokens(template).foreach {
      case Token.Lit(s)      => sb.append(s)
      case Token.Field(name) => fields.get(name) match
          case Some(v) => sb.append(sanitise(v))
          case None    => sb.append('{').append(name).append('}')
    }
    sb.toString

  /** Every `{name}` this template references, in order, duplicates included; escaped and lone braces name nothing. */
  def placeholders(template: String): List[String] =
    tokens(template).toList.collect { case Token.Field(name) => name }

/**
 * The `widgets[]` key's schema, defaults and validator, and the
 * slot list the bar renders from it. Pure (`core`); the reader the shell
 * starts or stops per kind is strut's own concern (`strut/src/strut/sys/`),
 * not this module's.
 */
object WidgetConfig:

  /**
   * Kinds the live panel already renders (`PanelState`'s own fields,
   * `core.panel.PanelView`): the two always-present ones, and the six
   * sensor kinds wired into
   * `strut.Main`'s poll loop. The other fourteen `system-data-inventory`
   * families have a reader and a widget,
   * reachable through `strut --probe <kind>`, but no slot in the live bar
   * yet — AC "kinds whose family is not yet implemented" (Choice:
   * "implemented" here means "wired into the live panel", not "the family
   * ticket is done"; wiring each one in is follow-up work for whichever
   * ticket adds its `strut.Main` reader).
   */
  val implementedKinds: Set[WidgetKind] =
    Set(WidgetKind.Workspace, WidgetKind.Clock, WidgetKind.Cpu, WidgetKind.Memory,
      WidgetKind.Disk, WidgetKind.Temperature, WidgetKind.Battery, WidgetKind.Network)

  /**
   * Design §7's default set, in bar order: `workspace` (start), then
   * end-aligned `cpu`, `memory`, `disk`, `temperature`, `radio`,
   * `network`, `battery`, `locks`, `clock`.
   */
  val default: List[WidgetEntry] = List(
    WidgetEntry(WidgetKind.Workspace, align = Align.Start),
    WidgetEntry(WidgetKind.Cpu),
    WidgetEntry(WidgetKind.Memory),
    WidgetEntry(WidgetKind.Disk),
    WidgetEntry(WidgetKind.Temperature),
    WidgetEntry(WidgetKind.Radio),
    WidgetEntry(WidgetKind.Network),
    WidgetEntry(WidgetKind.Battery),
    WidgetEntry(WidgetKind.Locks),
    WidgetEntry(WidgetKind.Clock)
  )

  private val EntryKeys = Set("kind", "enabled", "align", "format", "interval_ms")

  private val alignNames = Map(Align.Start -> "start", Align.Center -> "center", Align.End -> "end")

  /**
   * Pure, total validation over already-decoded entries (the properties
   * `WidgetConfigSpec` covers): a duplicate kind collapses to the first;
   * an `intervalMs` below [[WidgetKind.minIntervalMs]] is clamped; a
   * `format` longer than [[Format.MaxTemplate]] or naming a field the kind
   * does not have is dropped to `None` (the kind's
   * [[WidgetKind.defaultFormat]]) with one warning; a kind outside [[implementedKinds]] is warned
   * `widget kind <name> not available`. Never drops an entry — only the
   * JSON-decode step (`parse`) can do that, and only for an unknown kind.
   */
  def validate(entries: List[WidgetEntry]): (List[WidgetEntry], List[String]) =
    val warnings = List.newBuilder[String]

    val seen = scala.collection.mutable.Set.empty[WidgetKind]
    val deduped = entries.filter { e =>
      if seen.contains(e.kind) then
        warnings += s"widgets: duplicate kind '${WidgetKind.name(e.kind)}', keeping the first"
        false
      else
        seen += e.kind
        true
    }

    val clamped = deduped.map { e =>
      (WidgetKind.minIntervalMs.get(e.kind), e.intervalMs) match
        case (Some(min), Some(ms)) if ms < min =>
          warnings += s"widgets[${WidgetKind.name(e.kind)}]: interval_ms $ms is below the minimum ${min}ms; clamped"
          e.copy(intervalMs = Some(min))
        case _ => e
    }

    val formatted = clamped.map { e =>
      e.format.fold(e) { fmt =>
        val known   = WidgetKind.fields.getOrElse(e.kind, Set.empty)
        val unknown = Format.placeholders(fmt).distinct.filterNot(known.contains)
        val reason =
          if fmt.length > Format.MaxTemplate then Some(s"is longer than ${Format.MaxTemplate} chars")
          else if unknown.nonEmpty then Some(s"names unknown field${if unknown.size > 1 then "s" else ""} ${unknown.map(n => s"'{$n}'").mkString(", ")}")
          else None
        reason.fold(e) { r =>
          warnings += s"widgets[${WidgetKind.name(e.kind)}]: format $r; using the default format"
          e.copy(format = None)
        }
      }
    }

    formatted.foreach { e =>
      if e.enabled && !implementedKinds.contains(e.kind) then
        warnings += s"widget kind ${WidgetKind.name(e.kind)} not available"
    }

    (formatted, warnings.result())

  /** One entry; `None` only when `kind` is missing or not one of [[WidgetKind]]'s spellings — the AC's "unknown kind … is a warning, not an error … the entry is skipped". Every other bad field falls back to its own default, with a warning, and the entry survives. */
  private def parseEntry(i: Int, fs: Map[String, Json]): (Option[WidgetEntry], List[String]) =
    val warnings = List.newBuilder[String]
    fs.keys.foreach(k => if !EntryKeys.contains(k) then warnings += s"unknown key 'widgets[$i].$k'")

    val kind = fs.get("kind") match
      case Some(Json.Str(s)) =>
        val k = WidgetKind.parse(s)
        if k.isEmpty then warnings += s"widgets[$i]: unknown kind '$s', skipped"
        k
      case other => warnings += s"widgets[$i]: kind ${other.map(Json.show).getOrElse("missing")} must be a string"; None

    val enabled = fs.get("enabled") match
      case None               => true
      case Some(Json.Bool(b)) => b
      case Some(j)            => warnings += s"widgets[$i]: enabled ${Json.show(j)} is not true|false; using true"; true

    val align = fs.get("align") match
      case None              => Align.End
      case Some(Json.Str(s)) =>
        alignNames.find(_._2 == s).map(_._1) match
          case Some(a) => a
          case None    => warnings += s"widgets[$i]: align ${Json.show(Json.Str(s))} is not start|center|end; using end"; Align.End
      case Some(j) => warnings += s"widgets[$i]: align ${Json.show(j)} is not start|center|end; using end"; Align.End

    val format = fs.get("format") match
      case None | Some(Json.Null) => None
      case Some(Json.Str(s))      => Some(s)
      case Some(j)                => warnings += s"widgets[$i]: format is not a string; using the default format"; None

    val intervalMs = fs.get("interval_ms") match
      case None | Some(Json.Null) => None
      case Some(Json.Num(n)) if n.isValidInt && n.toInt > 0 => Some(n.toInt)
      case Some(j) => warnings += s"widgets[$i]: interval_ms ${Json.show(j)} must be a positive integer; ignored"; None

    (kind.map(k => WidgetEntry(k, enabled, align, format, intervalMs)), warnings.result())

  /** Every `widgets[]` entry, decoded then [[validate]]d. */
  def parse(items: List[Json]): (List[WidgetEntry], List[String]) =
    val warnings = List.newBuilder[String]
    val decoded = items.zipWithIndex.map {
      case (Json.Obj(fs), i) => parseEntry(i, fs)
      case (other, i)        => (None, List(s"widgets[$i]: ${Json.show(other)} is not an object"))
    }
    decoded.foreach { case (_, ws) => warnings ++= ws }
    val (validated, vw) = validate(decoded.collect { case (Some(e), _) => e })
    (validated, warnings.result() ++ vw)

  def render(e: WidgetEntry): Json =
    Json.Obj(Map(
      "kind"        -> Json.Str(WidgetKind.name(e.kind)),
      "enabled"     -> Json.Bool(e.enabled),
      "align"       -> Json.Str(alignNames(e.align)),
      "format"      -> e.format.map(Json.Str(_)).getOrElse(Json.Null),
      "interval_ms" -> e.intervalMs.map(n => Json.Num(BigDecimal(n))).getOrElse(Json.Null)
    ))

  private def zeroWidth: (Size, Vector[Draw]) = (Size(0, 0), Vector.empty)

  /** The live reading `slot` draws for an implemented sensor kind; `""` for every other kind, same empty-until-first-tick convention as [[PanelState]]'s own fields. Public: `PanelView` reads it too, to decide whether a slot currently has anything to show. */
  def textOf(k: WidgetKind, s: PanelState): String = k match
    case WidgetKind.Cpu         => s.cpu
    case WidgetKind.Memory      => s.memory
    case WidgetKind.Disk        => s.disk
    case WidgetKind.Temperature => s.thermal
    case WidgetKind.Battery     => s.battery
    case WidgetKind.Network     => s.net
    case _                      => ""

  /**
   * The text an implemented sensor slot draws — `""` (nothing
   * to show) until the family's first reading, else the entry's `format`
   * (or the kind's [[WidgetKind.defaultFormat]]) over `state.fields`.
   * Choice: while any placeholder has no value yet (e.g. `{usage}` before
   * the second cpu sample), or for a kind whose `fields` the panel does
   * not carry, the family's compact text is drawn instead of a literal
   * `{usage}`.
   */
  def liveText(e: WidgetEntry, state: PanelState): String =
    val compact = textOf(e.kind, state)
    if compact.isEmpty then ""
    else
      e.format.orElse(WidgetKind.defaultFormat.get(e.kind)) match
        case Some(fmt) =>
          val fs = state.fields.getOrElse(e.kind, Map.empty)
          if Format.placeholders(fmt).forall(fs.contains) then Format.render(fmt, fs) else compact
        case None => compact

  /** Two trailing spaces as a gap from the next slot, same as the panel's earlier sensor slots. */
  private def sensorText(text: String): String = s"$text  "

  /**
   * The [[Slot]] one entry renders as, deferred over `PanelState` (the
   * live reading for implemented kinds, through [[liveText]]; always
   * zero width for the rest). The rendered string goes to `Draw.Text`
   * (via `Clock.widget`) and nowhere else.
   */
  def slot(e: WidgetEntry): Slot[PanelState] =
    e.kind match
      case WidgetKind.Workspace =>
        Slot(state => state.session.fold(zeroWidth)(Workspaces.widget), e.align)
      case WidgetKind.Clock =>
        Slot(state => Clock.widget(state.clock), e.align)
      case k if implementedKinds.contains(k) =>
        Slot(state =>
          val text = liveText(e, state)
          if text.isEmpty then zeroWidth else Clock.widget(sensorText(text))
        , e.align)
      case _ =>
        Slot(_ => zeroWidth, e.align)

  /**
   * The bar's slot list (AC "Slot list"): enabled entries only, in their
   * configured order — disabled entries are absent, not zero width.
   */
  def slots(entries: List[WidgetEntry]): Vector[Slot[PanelState]] =
    entries.filter(_.enabled).toVector.map(slot)
