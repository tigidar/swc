package core.sys.light

/**
 * The `backlight` and `locks` widgets' compact and detail
 * text, and the `fields` map for the config format strings. Pure
 * and total.
 */
object LightFormat:

  private def kindName(k: BlType): String = k match
    case BlType.Firmware => "firmware"
    case BlType.Platform => "platform"
    case BlType.Raw       => "raw"
    case BlType.Other     => "other"

  private val LockLabels: List[(LedFn, String)] =
    List(LedFn.CapsLock -> "CAPS", LedFn.NumLock -> "NUM", LedFn.ScrollLock -> "SCRL")

  /** `bl 30%`; `bl off` while `!powerOn`; no backlight device at all -> `""` (zero width, design §7 — off by default). */
  def backlightCompact(b: Option[Backlight]): String = b match
    case None                    => ""
    case Some(bl) if !bl.powerOn => "bl off"
    case Some(bl)                => s"bl ${Backlight.pct(bl)}%"

  /** `CAPS NUM SCRL`, only those on, in that fixed order; no lock on -> `""` (zero width, design §7 — default on). */
  def locksCompact(ls: List[Led]): String =
    val on = Leds.locksOn(ls)
    LockLabels.collect { case (fn, label) if on.contains(fn) => label }.mkString(" ")

  /**
   * One line per backlight device, the lock states (always shown, so the
   * detail popup is never blank while idle), and the non-lock LEDs that
   * exist (keyboard backlight, mic mute). `ls` carries both lock and
   * non-lock LEDs; each is routed by [[LedFn]].
   */
  def detailLines(b: Option[Backlight], ls: List[Led]): List[String] =
    val backlightLines = b.toList.map(bl => s"${bl.name} ${kindName(bl.kind)} ${bl.actual}/${bl.max} (${Backlight.pct(bl)}%)")

    val on = Leds.locksOn(ls)
    val lockLines = LockLabels.map { case (fn, label) => s"$label ${if on.contains(fn) then "on" else "off"}" }

    val kbdLine = ls.filter(_.fn == LedFn.KbdBacklight).maxByOption(_.brightness)
      .map(l => s"keyboard backlight ${l.brightness}/${l.max}").toList

    val muteFn    = if ls.exists(_.fn == LedFn.MicMute) then Some(LedFn.MicMute) else if ls.exists(_.fn == LedFn.Mute) then Some(LedFn.Mute) else None
    val muteLines = muteFn.toList.flatMap { fn =>
      val label = if fn == LedFn.MicMute then "mic mute" else "mute"
      val onNow = ls.exists(l => l.fn == fn && l.brightness > 0)
      List(s"$label LED ${if onNow then "on" else "off"}")
    }

    backlightLines ++ lockLines ++ kbdLine ++ muteLines

  /** The format-string keys: `pct` the chosen backlight's percentage (`"0"` with none), `caps`/`num` `1`/`0`. */
  def fields(b: Option[Backlight], ls: List[Led]): Map[String, String] =
    val on = Leds.locksOn(ls)
    Map(
      "pct"  -> b.map(Backlight.pct).getOrElse(0).toString,
      "caps" -> (if on.contains(LedFn.CapsLock) then "1" else "0"),
      "num"  -> (if on.contains(LedFn.NumLock) then "1" else "0")
    )
