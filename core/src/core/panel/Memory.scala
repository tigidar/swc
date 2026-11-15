package core.panel

import core.sys.mem.{MemInfo, MemSummary}

/** Percentage of RAM in use; `None` when `/proc/meminfo` is unreadable or missing `MemTotal` (R1 discipline). */
final case class MemoryReading(usedPct: Option[Int])

/**
 * The memory widget's compact reading from `/proc/meminfo` —
 * `MemAvailable` preferred over `MemFree` (`core.sys.mem` owns the full model,
 * swap and the detail view). Parsing/formatting is pure; reading the file
 * is the imperative shell's job. One meminfo parser:
 * this consumes [[MemInfo.summary]] rather than parsing the file itself.
 */
object Memory:

  /** `text` is `/proc/meminfo`'s raw content, `None` when unreadable. */
  def reading(text: Option[String]): MemoryReading =
    MemoryReading(text.flatMap(t => MemInfo.summary(MemInfo.parse(t))).flatMap(usedPercent))

  /** `None` when `totalKb <= 0` (no division by zero). */
  private def usedPercent(s: MemSummary): Option[Int] =
    if s.totalKb <= 0 then None
    else Some(math.min(100, math.max(0, math.round((s.totalKb - s.availableKb) * 100.0 / s.totalKb).toInt)))

  /** `62%`; unreadable or missing `MemTotal` is `no reading`. */
  def compact(r: MemoryReading): String = r.usedPct.fold("no reading")(p => s"$p%")
