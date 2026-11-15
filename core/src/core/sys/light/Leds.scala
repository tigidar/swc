package core.sys.light

/** Well-known LED function names (`leds/well-known-leds.txt`). */
enum LedFn:
  case CapsLock, NumLock, ScrollLock, KbdBacklight, MicMute, Mute

/** One `/sys/class/leds/<dir>` snapshot (`ABI/testing/sysfs-class-led`); `dir` is the leaf directory name. */
final case class Led(dir: String, fn: LedFn, brightness: Int, max: Int)

/**
 * Pure classifier for LED directory names and aggregator for lock state. R1:
 * an unrecognised function name (vendor, `phy*-led`, `*::fnlock`) -> `None`.
 */
object Leds:

  private val ByName: Map[String, LedFn] = Map(
    "capslock"      -> LedFn.CapsLock,
    "numlock"       -> LedFn.NumLock,
    "scrolllock"    -> LedFn.ScrollLock,
    "kbd_backlight" -> LedFn.KbdBacklight,
    "micmute"       -> LedFn.MicMute,
    "mute"          -> LedFn.Mute
  )

  /** The text after the **last** `::` (`input0::capslock` -> `capslock`); no `::` (`phy0-led`) -> `None`. */
  def ledFn(dirName: String): Option[LedFn] =
    val idx = dirName.lastIndexOf("::")
    if idx < 0 then None
    else ByName.get(dirName.substring(idx + 2))

  private val LockFns: List[LedFn] = List(LedFn.CapsLock, LedFn.NumLock, LedFn.ScrollLock)

  /** A lock is on if **any** device's LED of that function has `brightness > 0` (several keyboards). */
  def locksOn(ls: List[Led]): List[LedFn] =
    LockFns.filter(fn => ls.exists(l => l.fn == fn && l.brightness > 0))
