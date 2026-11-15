package core.sys.netio

/**
 * One `/proc/net/dev` row's cumulative byte/packet/
 * error counters, both directions.
 */
final case class IfCounters(
  iface: String,
  rxBytes: Long,
  rxPackets: Long,
  txBytes: Long,
  txPackets: Long,
  rxErrs: Long,
  txErrs: Long
)

/**
 * Pure parser for `/proc/net/dev`. Two header lines,
 * then one row per interface: `<iface>: <16 numeric columns>` — the
 * interface name ends at the first `:`, and the first receive column may
 * abut it directly (`eth0:123 …`, no space). The 16 columns are receive
 * (bytes, packets, errs, drop, fifo, frame, compressed, multicast) then
 * transmit (bytes, packets, errs, drop, fifo, colls, carrier, compressed)
 * — only the six this family needs are kept. A row with fewer than 16
 * columns after the `:`, or any non-numeric column, is dropped — never
 * thrown on (R1).
 */
object NetDev:

  private val NumColumns = 16

  def parse(text: String): List[IfCounters] =
    text.linesIterator.drop(2).flatMap(parseLine).toList

  private def parseLine(line: String): Option[IfCounters] =
    val colon = line.indexOf(':')
    if colon < 0 then None
    else
      val iface  = line.substring(0, colon).trim
      val fields = line.substring(colon + 1).trim.split("\\s+").filter(_.nonEmpty)
      if fields.length < NumColumns then None
      else
        val nums = fields.take(NumColumns).map(_.toLongOption)
        if nums.exists(_.isEmpty) then None
        else
          val cols = nums.map(_.get)
          Some(IfCounters(iface, cols(0), cols(1), cols(8), cols(9), cols(2), cols(10)))

  /**
   * For sysfs-reading plugins: `/sys/class/net/<if>/statistics/{rx,tx}_bytes`.
   * Packet and error counts are not available from
   * these two files alone and are `0`. `None` only when neither `rx` nor
   * `tx` parses — an unreadable file degrades to a `0` byte count, not a
   * dropped interface, since the other direction may still be meaningful.
   */
  def fromSysfs(iface: String, rx: Option[String], tx: Option[String]): Option[IfCounters] =
    val rxBytes = rx.flatMap(_.trim.toLongOption)
    val txBytes = tx.flatMap(_.trim.toLongOption)
    if rxBytes.isEmpty && txBytes.isEmpty then None
    else Some(IfCounters(iface, rxBytes.getOrElse(0L), 0L, txBytes.getOrElse(0L), 0L, 0L, 0L))
