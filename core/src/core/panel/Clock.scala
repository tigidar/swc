package core.panel

import core.widget.{CellFont, Colour, Draw, Style, Widget}

/**
 * Local wall-clock time as the C shell reads it (`localtime_r`):
 * `month` 1–12, `weekday` 0 = Sunday … 6 = Saturday, `hour` 0–23.
 */
final case class ClockState(
  year:    Int,
  month:   Int,
  day:     Int,
  weekday: Int,
  hour:    Int,
  minute:  Int,
  second:  Int
)

/**
 * The clock's format — a strftime(3) subset, parsed once at
 * config load. `%H %I %M %S %p %Y %m %d %e %a %b %%`; anything else is a
 * parse error naming the directive.
 */
opaque type ClockFormat = Vector[ClockFormat.Piece]

object ClockFormat:

  enum Piece:
    case Lit(s: String)
    case Field(directive: Char)

  val Directives: String = "HIMSpYmdeab%"

  val DefaultSource: String = "%H:%M"
  val Default: ClockFormat  = Vector(Piece.Field('H'), Piece.Lit(":"), Piece.Field('M'))

  private val Days   = Vector("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
  private val Months = Vector("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

  /** `Left` names the first unknown directive, a trailing lone `%`, or an empty format. */
  def parse(s: String): Either[String, ClockFormat] =
    if s.isEmpty then Left("empty format")
    else
      val out = Vector.newBuilder[Piece]
      val lit = new StringBuilder
      def flush(): Unit = if lit.nonEmpty then { out += Piece.Lit(lit.result()); lit.clear() }
      var i   = 0
      var err = Option.empty[String]
      while err.isEmpty && i < s.length do
        val c = s(i)
        if c != '%' then { lit += c; i += 1 }
        else if i + 1 >= s.length then err = Some("trailing '%'")
        else
          val d = s(i + 1)
          if d == '%' then lit += '%'
          else if Directives.contains(d) then { flush(); out += Piece.Field(d) }
          else err = Some(s"unknown directive '%$d'")
          i += 2
      flush()
      err.toLeft(out.result())

  extension (f: ClockFormat)
    def pieces: Vector[Piece] = f

    /** The format's source text; `parse(show)` gives `f` back. */
    def show: String = f.map {
      case Piece.Lit(s)   => s.replace("%", "%%")
      case Piece.Field(d) => s"%$d"
    }.mkString

    /** Whether the rendered text can change within a minute. */
    def usesSeconds: Boolean = f.contains(Piece.Field('S'))

    def render(t: ClockState): String =
      def two(n: Int) = f"$n%02d"
      f.map {
        case Piece.Lit(s) => s
        case Piece.Field(d) => d match
          case 'H' => two(t.hour)
          case 'I' => two(if t.hour % 12 == 0 then 12 else t.hour % 12)
          case 'M' => two(t.minute)
          case 'S' => two(t.second)
          case 'p' => if t.hour < 12 then "AM" else "PM"
          case 'Y' => t.year.toString
          case 'm' => two(t.month)
          case 'd' => two(t.day)
          case 'e' => f"${t.day}%2d"
          case 'a' => Days(Math.floorMod(t.weekday, 7))
          case 'b' => Months(Math.floorMod(t.month - 1, 12))
          case _   => ""
      }.mkString

object Clock:
  val Font = CellFont.Spleen16x32
  private val Fg = Colour.argb(0xFFCDD6F4L)

  /**
   * The text to repaint after a tick, or `None` when it equals `shown` —
   * strut redraws only on change, never per tick.
   */
  def next(format: ClockFormat, shown: String, now: ClockState): Option[String] =
    val s = format.render(now)
    Option.when(s != shown)(s)

  /** The clock widget draws its already-formatted text. */
  val widget: Widget[String] = s =>
    (Font.textSize(s), Vector(Draw.Text(0, 0, s, Style(Fg))))
