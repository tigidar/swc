package strut.sys

import core.panel.{NetChoose, NetParse}
import core.sys.netio.{IfCounters, IfRate, NetDev, NetRate}

/**
 * `/proc/net/dev` through [[SysFile]] every 2 s
 * (design §2 S20), same "own cadence, gated internally" shape as
 * [[strut.sys.DiskIoReader]] — `tickMs` is the real elapsed time assumed
 * per call, so a reader built with a different cadence (the `--probe
 * netio` path, which drives `poll()` itself) passes its own.
 *
 * The compact interface is [[core.panel.NetChoose.choose]]:
 * the default-route interface if up, else the first up non-`lo`
 * interface. The network widget's own route/operstate reads live as private
 * methods on `strut.Main`, so this reader reads `/proc/net/route` and
 * each interface's `operstate` under `/sys/class/net` itself through
 * [[core.panel.NetParse]]'s parsers (taken as the simpler path).
 */
final class NetIoReader(tickMs: Int = NetIoReader.DefaultTickMs):
  private var sinceLastMs: Long        = 0L
  private var prev: List[IfCounters]   = Nil
  private var havePrev: Boolean        = false
  private var rates: List[IfRate]      = Nil
  private var first: Boolean           = true

  /** All interfaces' rates (for `detailLines`), and the chosen interface's rate (for `compact`). */
  def poll(force: Boolean = false): (List[IfRate], Option[IfRate]) =
    sinceLastMs += tickMs
    if first || force || sinceLastMs >= NetIoReader.PollMs then
      first = false
      val dtMs = sinceLastMs
      sinceLastMs = 0
      refresh(dtMs)
    (rates, chosen())

  private def refresh(dtMs: Long): Unit =
    val cur = readCounters()
    if havePrev then rates = NetRate.between(prev, cur, dtMs)
    prev = cur
    havePrev = true

  private def chosen(): Option[IfRate] =
    val defaultRoute = NetParse.defaultRouteIface(SysFile.read("/proc/net/route").getOrElse(""))
    val upByName      = SysFile.list("/sys/class/net").map(name => name -> isUp(name))
    NetChoose.choose(defaultRoute, upByName).flatMap(name => rates.find(_.iface == name))

  private def isUp(name: String): Boolean =
    val operstate = SysFile.read(s"/sys/class/net/$name/operstate").getOrElse("down")
    val carrier   = SysFile.read(s"/sys/class/net/$name/carrier")
    NetParse.operUp(operstate, carrier)

  private def readCounters(): List[IfCounters] =
    SysFile.read("/proc/net/dev").map(NetDev.parse).getOrElse(Nil)

object NetIoReader:
  private val DefaultTickMs = 1000
  private val PollMs        = 2000
