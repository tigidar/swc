package core.sys.netio

/** One interface's byte rate between two samples. */
final case class IfRate(iface: String, rxBps: Double, txBps: Double)

/**
 * The delta between two [[IfCounters]]
 * samples of the same interface set. Pure and total — the shell
 * (`strut.sys.NetIoReader`) owns the two `/proc/net/dev` reads and the
 * elapsed time between them.
 */
object NetRate:

  /**
   * An interface present in only one sample is omitted. Either byte
   * counter decreasing between `a` and `b` (a counter wrap, or an
   * interface re-created under the same name) omits that interface, same
   * rule as [[core.sys.diskio.DiskRate.between]]. `dtMs <= 0` yields `Nil`.
   */
  def between(a: List[IfCounters], b: List[IfCounters], dtMs: Long): List[IfRate] =
    if dtMs <= 0 then Nil
    else
      val byName = a.map(c => c.iface -> c).toMap
      b.flatMap(bc => byName.get(bc.iface).flatMap(ac => rate(ac, bc, dtMs)))

  private def rate(a: IfCounters, b: IfCounters, dtMs: Long): Option[IfRate] =
    if b.rxBytes < a.rxBytes || b.txBytes < a.txBytes then None
    else
      val dtSec = dtMs / 1000.0
      Some(IfRate(b.iface, (b.rxBytes - a.rxBytes) / dtSec, (b.txBytes - a.txBytes) / dtSec))
