package core.panel

/** Renders a [[NetReading]] to the network widget's one line of text. */
object NetFormat:

  /**
   * Fixed order `iface [ssid] [<n> dBm] [first V4, else first V6]`, single
   * spaces, e.g. `wlan0 MySSID -52 dBm 10.0.0.12`. `None`, `up == false`, or
   * no address renders `no link`. The result is truncated to `maxColumns`
   * code points (`maxColumns <= 0` renders empty).
   */
  def compact(r: Option[NetReading], maxColumns: Int): String =
    val rendered = r match
      case Some(reading) if reading.up && reading.addrs.nonEmpty =>
        List(
          Some(reading.iface),
          reading.ssid,
          reading.signal.map(d => s"${d.value} dBm"),
          firstAddr(reading.addrs)
        ).flatten.mkString(" ")
      case _ => "no link"
    truncate(rendered, maxColumns)

  private def firstAddr(addrs: List[Addr]): Option[String] =
    addrs.collectFirst { case Addr.V4(text) => text }
      .orElse(addrs.collectFirst { case Addr.V6(text) => text })

  private def truncate(s: String, maxColumns: Int): String =
    if maxColumns <= 0 then ""
    else
      val codePoints = s.codePoints().toArray
      if codePoints.length <= maxColumns then s
      else new String(codePoints, 0, maxColumns)
