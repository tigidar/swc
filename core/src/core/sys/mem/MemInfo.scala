package core.sys.mem

/**
 * One `/proc/meminfo` read, reduced to the fields the `memory` widget
 * needs (design §2 S5 of
 * the system-data inventory design). `estimated`
 * is set when `MemAvailable` (kernel < 3.14) was missing and `availableKb`
 * is the `MemFree + Buffers + Cached` fallback instead.
 */
final case class MemSummary(
  totalKb:        Long,
  availableKb:    Long,
  estimated:      Boolean,
  buffersCacheKb: Option[Long],
  shmemKb:        Option[Long],
  dirtyKb:        Option[Long],
  writebackKb:    Option[Long],
  swapTotalKb:    Long,
  swapFreeKb:     Long,
  zswapKb:        Option[Long],
  zswappedKb:     Option[Long]
)

/**
 * `/proc/meminfo` parser. Pure and total: a line this
 * kernel's format does not match is dropped, never thrown on (R1).
 * `core.panel.Memory` consumes [[summary]] — one meminfo parser, no second
 * one in `core.panel` (Decided).
 */
object MemInfo:

  /** `Key: value kB` lines (the `kB` suffix, or any trailing text, is ignored); key = text before `:`, value = the first integer token. A line without one is dropped. */
  def parse(text: String): Map[String, Long] =
    text.linesIterator.flatMap { line =>
      line.split(":", 2) match
        case Array(key, rest) => rest.trim.split("\\s+").headOption.flatMap(_.toLongOption).map(key.trim -> _)
        case _                => None
    }.toMap

  /**
   * `None` without `MemTotal`. `MemAvailable` preferred; absent (kernel
   * < 3.14) falls back to `MemFree + Buffers + Cached` with `estimated = true`.
   * `buffersCacheKb` is `Buffers + Cached + SReclaimable` only when all
   * three keys are present.
   */
  def summary(m: Map[String, Long]): Option[MemSummary] =
    m.get("MemTotal").map { total =>
      val buffers = m.get("Buffers")
      val cached  = m.get("Cached")

      val (availableKb, estimated) = m.get("MemAvailable") match
        case Some(avail) => (avail, false)
        case None        => (m.getOrElse("MemFree", 0L) + buffers.getOrElse(0L) + cached.getOrElse(0L), true)

      val buffersCacheKb =
        for b <- buffers; c <- cached; s <- m.get("SReclaimable") yield b + c + s

      MemSummary(
        totalKb        = total,
        availableKb    = availableKb,
        estimated      = estimated,
        buffersCacheKb = buffersCacheKb,
        shmemKb        = m.get("Shmem"),
        dirtyKb        = m.get("Dirty"),
        writebackKb    = m.get("Writeback"),
        swapTotalKb    = m.getOrElse("SwapTotal", 0L),
        swapFreeKb     = m.getOrElse("SwapFree", 0L),
        zswapKb        = m.get("Zswap"),
        zswappedKb     = m.get("Zswapped")
      )
    }
