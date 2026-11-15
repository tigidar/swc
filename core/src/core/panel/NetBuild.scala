package core.panel

/**
 * Assembles a [[NetReading]] from the pieces the imperative shell reads —
 * sysfs `operstate`/`carrier`, `/proc/net/wireless` and `getifaddrs` entries.
 * `NetChoose.choose` and the `NetParse` parsers already
 * do the hard parts; this is the one step gluing them to the
 * model.
 */
object NetBuild:

  /**
   * `Wireless` if the interface is listed in `/proc/net/wireless`; `Other`
   * for `lo`; else `Wired`. Virtual interfaces (`wg0`, `docker0`, …) read as
   * `Wired` — no cheap sysfs signal distinguishes them from a real NIC, and
   * `kind` is not consumed by [[NetFormat.compact]] today.
   */
  def classify(iface: String, wireless: Boolean): IfaceKind =
    if wireless then IfaceKind.Wireless
    else if iface == "lo" then IfaceKind.Other
    else IfaceKind.Wired

  /**
   * `up` and `addrs` come from the shell's sysfs/`getifaddrs` reads for
   * `iface`; `wireless` is that interface's `/proc/net/wireless` row, if
   * any; `ssid` is the active SSID from the shell's `nmcli` poll (not
   * restricted to this interface — there is normally at most one active
   * Wi-Fi connection on the host).
   */
  def build(
    iface:    String,
    up:       Boolean,
    addrs:    List[Addr],
    wireless: Option[WirelessLine],
    ssid:     Option[String]
  ): NetReading =
    NetReading(iface, classify(iface, wireless.isDefined), up, addrs, ssid, wireless.map(_.level))
