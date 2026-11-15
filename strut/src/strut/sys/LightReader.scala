package strut.sys

import core.sys.light.{Backlight, Led, LedFn, Leds}

/**
 * Every attribute file under `/sys/class/backlight` and
 * `/sys/class/leds` through [[SysFile]].
 *
 * Directory listing (which backlight devices and LED directories exist, and
 * which LED directories classify as a well-known function) is cached and
 * re-listed only on `SIGUSR2` (`force = true`) or every **10 s** (keyboards
 * hotplug) — same "list cached, bodies re-read on their own cadence" shape
 * as [[HwmonReader]].
 *
 * Lock LEDs (Caps/Num/Scroll) are re-read on **every** `poll()` call — this
 * reader's own granularity is its `tickMs` constructor parameter, meant to
 * be driven at **250 ms**. Backlight and the non-lock LEDs (keyboard
 * backlight, mic-mute, mute) are re-read only every **1 s**, gated
 * internally by an elapsed-ms counter (same "called every tick, gated
 * internally" shape as [[HwmonReader]]'s channel bodies).
 *
 * Choice (design §2 S14's "second timerfd or tick subdivision", Implementer
 * picks): **a second, dedicated timerfd** at 250 ms, not a subdivision of
 * [[strut.Main.TickMs]] — subdividing the main 1 Hz tick would force every
 * other family's reader (`CpuReader`, `MemReader`, `DiskReader`, …) to be
 * re-tuned for the new tick granularity, a much larger blast radius for one
 * family's cadence. That second timerfd is not yet wired into
 * [[strut.Main]]'s live poll loop — same "reachable only through `--probe`,
 * not the live panel" precedent as [[HwmonReader]], [[PowerReader]],
 * [[PsiReader]], [[CpuFreqReader]] and [[DiskIoReader]]; the
 * widget-list wiring is where every family's reader joins the live loop.
 */
final class LightReader(tickMs: Int = LightReader.DefaultTickMs):
  private var relistElapsedMs = 0
  private var slowElapsedMs   = 0
  private var first           = true

  private var backlightDirs = List.empty[String]
  private var lockLedDirs   = List.empty[(String, LedFn)]
  private var otherLedDirs  = List.empty[(String, LedFn)]

  private var backlight: Option[Backlight] = None
  private var lockLeds: List[Led]          = Nil
  private var otherLeds: List[Led]         = Nil

  def poll(force: Boolean = false): (Option[Backlight], List[Led]) =
    if first || force || relistElapsedMs >= LightReader.RelistMs then
      relistElapsedMs = 0
      relist()
    else relistElapsedMs += tickMs

    lockLeds = readLeds(lockLedDirs)

    if first || force || slowElapsedMs >= LightReader.SlowMs then
      slowElapsedMs = 0
      backlight = Backlight.choose(readBacklights())
      otherLeds = readLeds(otherLedDirs)
    else slowElapsedMs += tickMs

    first = false
    (backlight, lockLeds ++ otherLeds)

  private def isLock(fn: LedFn): Boolean = fn match
    case LedFn.CapsLock | LedFn.NumLock | LedFn.ScrollLock => true
    case _                                                 => false

  private def relist(): Unit =
    backlightDirs = SysFile.list(LightReader.BacklightDir)
    val classified = SysFile.list(LightReader.LedsDir).flatMap(name => Leds.ledFn(name).map(name -> _))
    lockLedDirs  = classified.filter { case (_, fn) => isLock(fn) }
    otherLedDirs = classified.filterNot { case (_, fn) => isLock(fn) }

  private def readBacklights(): List[Backlight] =
    backlightDirs.flatMap { name =>
      val dir = s"${LightReader.BacklightDir}/$name"
      Backlight.backlight(
        name,
        SysFile.read(s"$dir/type"),
        SysFile.read(s"$dir/actual_brightness"),
        SysFile.read(s"$dir/max_brightness"),
        SysFile.read(s"$dir/bl_power")
      )
    }

  private def readLeds(dirs: List[(String, LedFn)]): List[Led] =
    dirs.flatMap { case (name, fn) =>
      val dir = s"${LightReader.LedsDir}/$name"
      for
        b <- SysFile.read(s"$dir/brightness").map(_.trim).flatMap(_.toIntOption)
        m <- SysFile.read(s"$dir/max_brightness").map(_.trim).flatMap(_.toIntOption)
      yield Led(name, fn, b, m)
    }

object LightReader:
  private val DefaultTickMs = 250
  private val SlowMs        = 1000
  private val RelistMs      = 10000
  private val BacklightDir  = "/sys/class/backlight"
  private val LedsDir       = "/sys/class/leds"
