package strut.sys

import core.sys.hwmon.{Chip, Hwmon, HwmonFilter}

/**
 * Every `hwmonN` directory under `/sys/class/hwmon` through [[SysFile]].
 * Directory listing (which `hwmonN` dirs exist, and which channel files
 * each one has) is cached and re-listed only on `SIGUSR2` (`force = true`,
 * the shared "re-check everything" signal, design §5) or every 60 s — an
 * `opendir`/`readdir` per chip per poll is wasted traffic, same precedent
 * as [[DiskIoReader]]'s `linkCache`. Channel *bodies* (the actual values)
 * are re-read every 5 s (its own cadence, design §2 S11 — an `nvme` or
 * `drivetemp` read issues device I/O, decoupled from [[strut.Main.TickMs]],
 * same "called every tick, gated internally" shape as the other families).
 * `HwmonFilter.real` is applied here, not left to the caller (same
 * precedent as [[DiskReader]]'s `MountFilter.local`).
 */
final class HwmonReader(tickMs: Int = HwmonReader.DefaultTickMs):
  private var pollElapsedMs   = 0
  private var relistElapsedMs = 0
  private var listing         = List.empty[HwmonReader.ChipDir]
  private var chips           = List.empty[Chip]
  private var first           = true

  def poll(force: Boolean = false): List[Chip] =
    if first || force || relistElapsedMs >= HwmonReader.RelistMs then
      relistElapsedMs = 0
      listing = listChips()
    else relistElapsedMs += tickMs

    if first || force || pollElapsedMs >= HwmonReader.PollMs then
      pollElapsedMs = 0
      chips = readChips()
    else pollElapsedMs += tickMs

    first = false
    chips

  private def listChips(): List[HwmonReader.ChipDir] =
    SysFile.list(HwmonReader.HwmonDir).map { entry =>
      val dir = s"${HwmonReader.HwmonDir}/$entry"
      HwmonReader.ChipDir(dir, SysFile.list(dir).filter(Hwmon.channelFile(_).isDefined))
    }

  private def readChips(): List[Chip] =
    HwmonFilter.real(listing.map { cd =>
      val name       = SysFile.read(s"${cd.dir}/name").map(_.trim).getOrElse("")
      val devicePath = SysFile.realpath(s"${cd.dir}/device")
      val bodies     = cd.channelFiles.map(f => f -> SysFile.read(s"${cd.dir}/$f")).toMap
      Hwmon.chip(cd.dir, name, devicePath, bodies)
    })

object HwmonReader:
  private val DefaultTickMs = 1000
  private val PollMs        = 5000
  private val RelistMs      = 60000
  private val HwmonDir      = "/sys/class/hwmon"

  private final case class ChipDir(dir: String, channelFiles: List[String])
