package strut.sys

import core.sys.radio.{Adapters, Kill, Rfkill}

/**
 * Every attribute file under `/sys/class/rfkill` through
 * [[SysFile]], same "every attribute file through SysFile" shape as
 * [[LightReader]] and [[DrmReader]].
 *
 * rfkill entries (directory listing and each entry's four attribute files)
 * are re-read every **2 s** (design §2 S18) -- rfkill devices hot-plug
 * rarely enough, and the ABI's handful of small integer/word files are
 * cheap enough, that there is no separate "list cached, bodies re-read on
 * their own cadence" split here, unlike [[LightReader]]/[[DrmReader]]:
 * every poll at the 2 s cadence re-lists and re-reads everything.
 *
 * Adapter presence (`/sys/class/bluetooth`'s `hci` directories, and the
 * `/sys/class/net` entries that have a `wireless` subdirectory) is
 * re-listed only every **10 s** (design §2 S19) -- presence-only, changes
 * only on hardware hotplug.
 */
final class RadioReader(tickMs: Int = RadioReader.DefaultTickMs):
  private var killElapsedMs    = 0
  private var adapterElapsedMs = 0
  private var first            = true

  private var kills: List[Kill]  = Nil
  private var adapters: Adapters = Adapters(Nil, Nil)

  def poll(force: Boolean = false): (List[Kill], Adapters) =
    if first || force || killElapsedMs >= RadioReader.KillMs then
      killElapsedMs = 0
      kills = readKills()
    else killElapsedMs += tickMs

    if first || force || adapterElapsedMs >= RadioReader.AdapterMs then
      adapterElapsedMs = 0
      adapters = readAdapters()
    else adapterElapsedMs += tickMs

    first = false
    (kills, adapters)

  private def readKills(): List[Kill] =
    SysFile.list(RadioReader.RfkillDir).flatMap { dir =>
      val base = s"${RadioReader.RfkillDir}/$dir"
      Rfkill.kill(
        dir,
        SysFile.read(s"$base/type"),
        SysFile.read(s"$base/name"),
        SysFile.read(s"$base/soft"),
        SysFile.read(s"$base/hard")
      )
    }

  private def readAdapters(): Adapters =
    val bluetooth = SysFile.list(RadioReader.BluetoothDir)
    val wifi      = SysFile.list(RadioReader.NetDir).filter(n => SysFile.list(s"${RadioReader.NetDir}/$n").contains("wireless"))
    Adapters(bluetooth, wifi)

object RadioReader:
  private val DefaultTickMs = 2000
  private val KillMs        = 2000
  private val AdapterMs     = 10000
  private val RfkillDir     = "/sys/class/rfkill"
  private val BluetoothDir  = "/sys/class/bluetooth"
  private val NetDir        = "/sys/class/net"
