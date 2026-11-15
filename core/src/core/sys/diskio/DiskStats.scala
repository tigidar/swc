package core.sys.diskio

/**
 * One `/proc/diskstats` row's cumulative counters
 * (`admin-guide/iostats.rst`) — only the fields this family needs, by
 * position, not by column count (pre-4.18 has 14, 4.18+ adds discards to
 * 18, 5.5+ adds flush to 20).
 */
final case class DiskCounters(
  name: String,
  readsDone: Long,
  sectorsRead: Long,
  writesDone: Long,
  sectorsWritten: Long,
  ioMs: Long
)

/**
 * Pure parser for `/proc/diskstats`. A row with fewer
 * than 14 whitespace-separated columns, or a non-numeric field where a
 * number is expected, is dropped — never thrown on (R1).
 */
object DiskStats:

  private val MinColumns = 14

  def parse(text: String): List[DiskCounters] =
    text.linesIterator.flatMap(parseLine).toList

  private def parseLine(line: String): Option[DiskCounters] =
    val fields = line.trim.split("\\s+").toIndexedSeq
    if fields.length < MinColumns then None
    else
      for
        reads  <- fields(3).toLongOption
        secR   <- fields(5).toLongOption
        writes <- fields(7).toLongOption
        secW   <- fields(9).toLongOption
        ioMs   <- fields(12).toLongOption
      yield DiskCounters(fields(2), reads, secR, writes, secW, ioMs)
