package core.sys.system

/**
 * `/proc/uptime`'s first field, in seconds.
 * The one datum [[core.sys.system.SystemFormat.compact]] renders.
 */
object Uptime:

  /** The first float of `/proc/uptime`'s two-float line; malformed text -> `None` (R1). */
  def parse(text: String): Option[Double] =
    text.trim.split("\\s+").headOption.flatMap(_.toDoubleOption)

  /**
   * `up 5m` below 1 h (bare minutes), `up 2h05` below 1 d (hours + zero-padded
   * minutes, no unit letter on the minutes), `up 3d 4h` at or above 1 d
   * (days + hours); seconds are never shown. Negative input is clamped to 0.
   */
  def format(seconds: Double): String =
    val total = math.max(0L, seconds.toLong)
    val mins  = total / 60
    if total < 3600 then s"up ${mins}m"
    else if total < 86400 then
      val h = total / 3600
      val m = mins % 60
      f"up ${h}h$m%02d"
    else
      val d = total / 86400
      val h = (total % 86400) / 3600
      s"up ${d}d ${h}h"
