package core.panel

/** `link` from `/proc/net/wireless`; `level` already normalised to dBm. */
final case class WirelessLine(link: Int, level: Dbm)

/** One `nmcli -t -f ACTIVE,SSID,SIGNAL dev wifi` row; `signalPct` is a percentage, not dBm. */
final case class WifiLine(active: Boolean, ssid: String, signalPct: Int)

/**
 * Parsers for the three text sources the network widget reads
 * (design `panel-surface` §9): `/proc/net/wireless`, `nmcli -t` output, and
 * `/proc/net/route`. All total on arbitrary strings — a malformed line is
 * dropped, never thrown.
 */
object NetParse:

  /**
   * `/proc/net/wireless`: two header lines, then
   * `iface: status link. level. noise. nwid crypt frag retry misc beacon`.
   * `level` is dBm directly when `<= 0`; a positive value is the legacy
   * unsigned 8-bit encoding and maps to `level - 256`.
   */
  def wireless(text: String): Map[String, WirelessLine] =
    text.linesIterator.drop(2).flatMap(parseWirelessLine).toMap

  private def parseWirelessLine(line: String): Option[(String, WirelessLine)] =
    line.trim.split("\\s+").toList match
      case ifaceTok :: _status :: linkTok :: levelTok :: _ if ifaceTok.endsWith(":") =>
        for
          link  <- stripDot(linkTok).toIntOption
          level <- stripDot(levelTok).toIntOption
        yield
          val dbm = if level > 0 then level - 256 else level
          ifaceTok.dropRight(1) -> WirelessLine(link, Dbm(dbm))
      case _ => None

  private def stripDot(s: String): String = if s.endsWith(".") then s.dropRight(1) else s

  /**
   * `nmcli -t -f ACTIVE,SSID,SIGNAL dev wifi`: colon-separated fields,
   * `\:` and `\\` escaped (nmcli's terse escaping — run with `LC_ALL=C` so
   * `ACTIVE` stays `yes`/`no`). A line without exactly three fields, or with
   * `ACTIVE`/`SIGNAL` not parseable, is dropped.
   */
  def nmcliWifi(text: String): List[WifiLine] =
    text.linesIterator.flatMap(parseWifiLine).toList

  private def parseWifiLine(line: String): Option[WifiLine] =
    splitTerse(line) match
      case List(activeStr, ssid, signalStr) =>
        for
          active <- activeStr match
            case "yes" => Some(true)
            case "no"  => Some(false)
            case _     => None
          signal <- signalStr.toIntOption
        yield WifiLine(active, ssid, signal)
      case _ => None

  /** Splits on unescaped `:`, unescaping `\:` and `\\` in the same pass. */
  private def splitTerse(line: String): List[String] =
    val fields  = List.newBuilder[String]
    val current = new StringBuilder
    var i = 0
    while i < line.length do
      val c = line.charAt(i)
      if c == '\\' && i + 1 < line.length then
        current.append(line.charAt(i + 1))
        i += 2
      else if c == ':' then
        fields += current.toString
        current.clear()
        i += 1
      else
        current.append(c)
        i += 1
    fields += current.toString
    fields.result()

  /** The SSID of the row with `ACTIVE == yes`, if any. */
  def activeSsid(lines: List[WifiLine]): Option[String] =
    lines.collectFirst { case WifiLine(true, ssid, _) => ssid }

  /**
   * `/proc/net/route`: one header line, then tab/space-separated
   * `Iface Destination Gateway Flags RefCnt Use Metric Mask MTU Window IRTT`.
   * The default route is `Destination == 00000000` with the `RTF_UP` (0x1)
   * flag bit set; ties broken by the lowest `Metric`.
   */
  def defaultRouteIface(text: String): Option[String] =
    text.linesIterator.drop(1).flatMap(parseRouteLine).filter(_.isDefaultUp)
      .toList.sortBy(_.metric).headOption.map(_.iface)

  private final case class RouteRow(iface: String, metric: Int, isDefaultUp: Boolean)

  private def parseRouteLine(line: String): Option[RouteRow] =
    line.trim.split("\\s+").toList match
      case iface :: dest :: _gateway :: flagsHex :: _refcnt :: _use :: metricStr :: _ =>
        for
          flags  <- parseHex(flagsHex)
          metric <- metricStr.toIntOption
        yield RouteRow(iface, metric, dest.equalsIgnoreCase("00000000") && (flags & 0x1) != 0)
      case _ => None

  private def parseHex(s: String): Option[Int] =
    try Some(Integer.parseInt(s, 16))
    catch case _: NumberFormatException => None

  /** `up`, or `unknown` with `carrier == "1"` (e.g. a down-but-wired NIC). */
  def operUp(operstate: String, carrier: Option[String]): Boolean =
    val state = operstate.trim
    state == "up" || (state == "unknown" && carrier.exists(_.trim == "1"))
