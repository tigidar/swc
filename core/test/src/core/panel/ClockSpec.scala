package core.panel

import java.time.{LocalDateTime, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.Locale

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.{Arbitrary, Gen}

/** Generators shared with [[StrutConfigSpec]]. */
object ClockGen:

  /** Any instant from 1970 to 2100, as `localtime_r` would split it (UTC). */
  val dateTime: Gen[LocalDateTime] =
    Gen.choose(0L, 4102444799L).map(s => LocalDateTime.ofEpochSecond(s, 0, ZoneOffset.UTC))

  def state(t: LocalDateTime): ClockState =
    ClockState(t.getYear, t.getMonthValue, t.getDayOfMonth, t.getDayOfWeek.getValue % 7,
      t.getHour, t.getMinute, t.getSecond)

  given Arbitrary[ClockState] = Arbitrary(dateTime.map(state))

  /** Text without `%`, any code point the Latin-1 font covers. */
  private val literal: Gen[String] =
    val ch = Gen.oneOf(Gen.choose(' ', '~'), Gen.choose('\u00a0', '\u00ff')).map(c => if c == '%' then '#' else c)
    Gen.choose(1, 8).flatMap(n => Gen.listOfN(n, ch)).map(_.mkString)

  private val piece: Gen[String] =
    Gen.oneOf(Gen.oneOf(ClockFormat.Directives.toSeq).map(d => s"%$d"), literal)

  /** Format sources `ClockFormat.parse` accepts. */
  val source: Gen[String] =
    Gen.choose(1, 6).flatMap(n => Gen.listOfN(n, piece)).map(_.mkString)

  val format: Gen[ClockFormat] =
    source.map(s => ClockFormat.parse(s).fold(e => throw new AssertionError(e), identity))

class ClockSpec extends ScalaCheckSuite:
  import ClockGen.given

  private def fmt(s: String): ClockFormat = ClockFormat.parse(s).toOption.get

  // ── examples ────────────────────────────────────────────────────────

  private val t = ClockState(2026, 10, 3, 6, 9, 5, 7) // Sat 2026-10-03 09:05:07

  test("the default is HH:MM, 24-hour, zero-padded"):
    assertEquals(ClockFormat.Default.render(t), "09:05")
    assertEquals(ClockFormat.parse(ClockFormat.DefaultSource), Right(ClockFormat.Default))

  test("every directive"):
    assertEquals(fmt("%a %e %b %Y %m/%d %I:%M:%S %p %H 100%%").render(t),
      "Sat  3 Oct 2026 10/03 09:05:07 AM 09 100%")

  test("12-hour clock: midnight and noon are 12"):
    assertEquals(fmt("%I %p").render(t.copy(hour = 0)), "12 AM")
    assertEquals(fmt("%I %p").render(t.copy(hour = 12)), "12 PM")
    assertEquals(fmt("%I %p").render(t.copy(hour = 23)), "11 PM")

  test("parse errors name the problem"):
    assertEquals(ClockFormat.parse(""), Left("empty format"))
    assertEquals(ClockFormat.parse("%H:%Q"), Left("unknown directive '%Q'"))
    assertEquals(ClockFormat.parse("%H%"), Left("trailing '%'"))

  test("Latin-1 literals pass through (the panel font covers them)"):
    assertEquals(fmt("kl. %H.%M · Ø").render(t), "kl. 09.05 · Ø")

  // ── properties ──────────────────────────────────────────────────────

  private val oracle = List(
    "%Y-%m-%d %H:%M:%S" -> "yyyy-MM-dd HH:mm:ss",
    "%a %b %e"          -> "EEE MMM ppd",
    "%I:%M %p"          -> "hh:mm a"
  )

  property("render agrees with java.time's formatter on every instant"):
    forAll(ClockGen.dateTime, Gen.oneOf(oracle)): (dt, pair) =>
      val (ours, theirs) = pair
      fmt(ours).render(ClockGen.state(dt)) ==
        DateTimeFormatter.ofPattern(theirs, Locale.ENGLISH).format(dt).replace("a.m.", "AM").replace("p.m.", "PM")

  property("parse(show(f)) == f"):
    forAll(ClockGen.format): f =>
      ClockFormat.parse(f.show) == Right(f)

  property("parse never throws on arbitrary strings"):
    forAll: (s: String) =>
      ClockFormat.parse(s)
      true

  property("every generated source parses"):
    forAll(ClockGen.source): s =>
      ClockFormat.parse(s).isRight

  property("width is fixed per format: the panel slot never jitters between ticks"):
    forAll(ClockGen.format, Arbitrary.arbitrary[ClockState], Arbitrary.arbitrary[ClockState]): (f, a, b) =>
      // %Y is four digits for 1970..2100; every other field is fixed-width.
      f.render(a).length == f.render(b).length

  property("redraw only on change: next is None exactly when the text is unchanged"):
    forAll(ClockGen.format, Arbitrary.arbitrary[ClockState], Arbitrary.arbitrary[ClockState]): (f, a, b) =>
      Clock.next(f, f.render(a), b) == Option.when(f.render(a) != f.render(b))(f.render(b))

  property("a format without %S never redraws within a minute"):
    forAll(ClockGen.format.suchThat(!_.usesSeconds), Arbitrary.arbitrary[ClockState], Gen.choose(0, 59)): (f, a, s) =>
      Clock.next(f, f.render(a), a.copy(second = s)).isEmpty

  property("the default format redraws at every minute boundary"):
    forAll: (a: ClockState) =>
      val later = if a.minute < 59 then a.copy(minute = a.minute + 1) else a.copy(minute = 0, hour = (a.hour + 1) % 24)
      Clock.next(ClockFormat.Default, ClockFormat.Default.render(a), later).nonEmpty
