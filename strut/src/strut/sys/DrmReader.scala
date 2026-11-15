package strut.sys

import core.sys.drm.{Connector, Drm, Edid, Gpu}

/**
 * Every attribute file under `/sys/class/drm` through
 * [[SysFile]].
 *
 * Directory listing (which connector and card directories exist) and each
 * card's static PCI identity (`vendor`, `device`, `boot_vga`, the `driver`
 * symlink's basename — these never change once a card is bound) are cached
 * and re-read only on `SIGUSR2` (`force = true`) or every 60 s, same
 * "list cached, bodies re-read on their own cadence" shape as
 * [[HwmonReader]]. Connector attributes and each card's `runtime_status`
 * are re-read every **5 s** (design §2 S15/S16).
 *
 * Reading `runtime_status` is a PM-core attribute and does not wake a
 * suspended device; nothing else under a card's `device` directory is read
 * while it reports `suspended` (the ticket's own rule) — concretely, the
 * `device/hwmon` listing is skipped that poll, and the card's identity
 * fields keep their last-known (static) values instead of being re-read.
 *
 * EDID (`SysFile.readBytes(edid, 512)`, over the stable 128-byte base
 * block) is read only when a connector is connected **and** its `status`
 * changed since the previous poll — same "re-read only on change" shape as
 * [[LightReader]]'s backlight choice, cheaper than decoding a fresh EDID
 * every 5 s for a monitor that never moved.
 */
final class DrmReader(tickMs: Int = DrmReader.DefaultTickMs):
  private var relistElapsedMs = 0
  private var pollElapsedMs   = 0
  private var first           = true

  private var connectorDirs = List.empty[DrmReader.ConnectorDir]
  private var cardNames     = List.empty[String]
  private var staticIdent   = Map.empty[String, DrmReader.Ident]

  private var lastStatus  = Map.empty[String, String]
  private var lastMonitor = Map.empty[String, Option[String]]

  private var connectors = List.empty[Connector]
  private var gpus       = List.empty[Gpu]

  def poll(force: Boolean = false): (List[Connector], List[Gpu]) =
    if first || force || relistElapsedMs >= DrmReader.RelistMs then
      relistElapsedMs = 0
      relist()
    else relistElapsedMs += tickMs

    if first || force || pollElapsedMs >= DrmReader.PollMs then
      pollElapsedMs = 0
      connectors = readConnectors()
      gpus       = readGpus()
    else pollElapsedMs += tickMs

    first = false
    (connectors, gpus)

  private def relist(): Unit =
    val entries   = SysFile.list(DrmReader.DrmDir)
    connectorDirs = entries.flatMap(e => Drm.connectorName(e).map { case (card, name) => DrmReader.ConnectorDir(e, card, name) })
    cardNames     = entries.filter(_.matches("""card\d+"""))
    staticIdent   = cardNames.map(card => card -> readIdent(card)).toMap

  private def readIdent(card: String): DrmReader.Ident =
    val base    = s"${DrmReader.DrmDir}/$card/device"
    val vendor  = SysFile.read(s"$base/vendor").flatMap(parseHex).getOrElse(0)
    val device  = SysFile.read(s"$base/device").flatMap(parseHex).getOrElse(0)
    val driver  = SysFile.realpath(s"$base/driver").map(_.split('/').last)
    val bootVga = SysFile.read(s"$base/boot_vga").map(_.trim).contains("1")
    DrmReader.Ident(vendor, device, driver, bootVga)

  private def parseHex(s: String): Option[Int] =
    scala.util.Try(Integer.parseInt(s.trim.stripPrefix("0x"), 16)).toOption

  private def readConnectors(): List[Connector] =
    connectorDirs.map { cd =>
      val full      = s"${DrmReader.DrmDir}/${cd.dir}"
      val status    = SysFile.read(s"$full/status")
      val enabled   = SysFile.read(s"$full/enabled")
      val dpms      = SysFile.read(s"$full/dpms")
      val modes     = SysFile.read(s"$full/modes")
      val connected = status.map(_.trim).contains("connected")
      val statusKey = status.map(_.trim).getOrElse("")
      val changed   = lastStatus.get(cd.dir).forall(_ != statusKey)

      val monitor =
        if connected && changed then
          val m = SysFile.readBytes(s"$full/edid", 512).flatMap(Edid.monitorName)
          lastMonitor += cd.dir -> m
          m
        else if connected then lastMonitor.getOrElse(cd.dir, None)
        else None

      lastStatus += cd.dir -> statusKey
      Drm.connector(cd.card, cd.name, status, enabled, dpms, modes, monitor)
    }

  private def readGpus(): List[Gpu] =
    cardNames.map { card =>
      val base      = s"${DrmReader.DrmDir}/$card/device"
      val runtime   = SysFile.read(s"$base/power/runtime_status").map(_.trim)
      val suspended = runtime.contains("suspended")
      val ident     = staticIdent.getOrElse(card, DrmReader.Ident(0, 0, None, false))
      val hwmon     = if suspended then None else SysFile.list(s"$base/hwmon").headOption
      Gpu(card, ident.vendor, ident.device, ident.driver, ident.bootVga, runtime, hwmon)
    }

object DrmReader:
  private val DefaultTickMs = 1000
  private val PollMs        = 5000
  private val RelistMs      = 60000
  private val DrmDir        = "/sys/class/drm"

  private final case class ConnectorDir(dir: String, card: String, name: String)
  private final case class Ident(vendor: Int, device: Int, driver: Option[String], bootVga: Boolean)
