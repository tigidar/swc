package strut.sys

import core.sys.system.{OsRelease, SystemInfo, Uptime}

import scala.scalanative.unsafe.*
import scala.scalanative.posix.sys.utsname
import scala.scalanative.posix.sys.utsnameOps.*

/**
 * `/proc/sys/kernel/{hostname,
 * osrelease,ostype,tainted}`, `/proc/sys/kernel/random/boot_id`,
 * `/etc/os-release` (fallback `/usr/lib/os-release`) and
 * `/sys/class/dmi/id/{sys_vendor,product_name,product_version,
 * bios_version}` through [[SysFile]] once at start-up and on `SIGUSR2`
 * (`force = true`), same "own cadence, gated internally" shape as
 * [[PsiReader]]. `hostname` and `/proc/uptime` each poll on their own
 * independent 60 s cadence, decoupled from the static group and from each
 * other.
 *
 * **Choice** (open design point, resolved here): `uname(2)` is the AC's
 * documented fallback only for `osrelease`/`ostype` together -- one
 * syscall gives both `release` and `sysname`, so an unreadable
 * `/proc/sys/kernel/osrelease` falls back to `uname(2)` for `kernel`
 * *and* `osType` rather than mixing a syscall value with a still-attempted
 * sysctl read.
 *
 * Serials and `product_uuid` are never read (design §2 S25: `0400`,
 * identifying).
 */
final class SystemReader(tickMs: Int = SystemReader.DefaultTickMs):
  import SystemReader.*

  private var hostnameElapsedMs = 0
  private var uptimeElapsedMs   = 0
  private var first             = true

  private var hostname:       Option[String] = None
  private var kernel:         Option[String] = None
  private var osType:         Option[String] = None
  private var tainted:        Option[Long]   = None
  private var bootId:         Option[String] = None
  private var os:              Option[String] = None
  private var vendor:          Option[String] = None
  private var product:         Option[String] = None
  private var productVersion:  Option[String] = None
  private var bios:            Option[String] = None
  private var uptimeS:         Option[Double] = None

  def poll(force: Boolean = false): SystemInfo =
    if first || force then readStatic()

    if first || hostnameElapsedMs >= HostnameMs then
      hostnameElapsedMs = 0
      hostname = readHostname()
    else hostnameElapsedMs += tickMs

    if first || uptimeElapsedMs >= UptimeMs then
      uptimeElapsedMs = 0
      uptimeS = SysFile.read(UptimePath).flatMap(Uptime.parse)
    else uptimeElapsedMs += tickMs

    first = false
    SystemInfo(hostname, kernel, osType, tainted, bootId, os, vendor, product, productVersion, bios, uptimeS)

  private def readStatic(): Unit =
    hostname = readHostname()
    readKernelAndOsType()
    tainted = SysFile.read(TaintedPath).flatMap(_.trim.toLongOption)
    bootId  = SysFile.read(BootIdPath).map(_.trim)
    os      = SysFile.read(EtcOsRelease).orElse(SysFile.read(UsrLibOsRelease)).flatMap(t => OsRelease.prettyName(OsRelease.parse(t)))
    vendor         = SysFile.read(s"$DmiDir/sys_vendor").map(_.trim)
    product        = SysFile.read(s"$DmiDir/product_name").map(_.trim)
    productVersion = SysFile.read(s"$DmiDir/product_version").map(_.trim)
    bios           = SysFile.read(s"$DmiDir/bios_version").map(_.trim)

  private def readHostname(): Option[String] = SysFile.read(HostnamePath).map(_.trim)

  private def readKernelAndOsType(): Unit =
    SysFile.read(OsReleasePath).map(_.trim) match
      case Some(release) =>
        kernel = Some(release)
        osType = SysFile.read(OsTypePath).map(_.trim)
      case None =>
        val u  = unameFallback()
        kernel = u.map(_._1)
        osType = u.map(_._2)

  private def unameFallback(): Option[(String, String)] =
    Zone:
      val buf = stackalloc[utsname.utsname]()
      if utsname.uname(buf) != 0 then None
      else Some((fromCString(buf.release.at(0).asInstanceOf[CString]), fromCString(buf.sysname.at(0).asInstanceOf[CString])))

object SystemReader:
  private val DefaultTickMs = 1000
  private val HostnameMs    = 60000
  private val UptimeMs      = 60000

  private val HostnamePath    = "/proc/sys/kernel/hostname"
  private val OsReleasePath   = "/proc/sys/kernel/osrelease"
  private val OsTypePath      = "/proc/sys/kernel/ostype"
  private val TaintedPath     = "/proc/sys/kernel/tainted"
  private val BootIdPath      = "/proc/sys/kernel/random/boot_id"
  private val EtcOsRelease    = "/etc/os-release"
  private val UsrLibOsRelease = "/usr/lib/os-release"
  private val DmiDir          = "/sys/class/dmi/id"
  private val UptimePath      = "/proc/uptime"
