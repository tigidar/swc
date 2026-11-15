package strut.sys

import core.sys.power.{PowerSupply, Supply}

/**
 * Every `/sys/class/power_supply/<name>/uevent` through
 * [[SysFile]], one read per supply every **5 s** (design §2 S12) -- a
 * battery read triggers an ACPI query, so not faster, same "own cadence,
 * gated internally" shape as [[PsiReader]]. A supply whose `uevent` cannot
 * be read (the directory vanished between `list` and `read`) is dropped
 * from that poll, not replaced by an empty [[Supply]] (R1).
 */
final class PowerReader(tickMs: Int = PowerReader.DefaultTickMs):
  private var elapsedMs             = 0
  private var supplies: List[Supply] = Nil
  private var first                  = true

  def poll(force: Boolean = false): List[Supply] =
    if first || force then
      first = false
      elapsedMs = 0
      supplies = readAll()
    else
      elapsedMs += tickMs
      if elapsedMs >= PowerReader.PollMs then
        elapsedMs = 0
        supplies = readAll()
    supplies

  private def readAll(): List[Supply] =
    SysFile.list(PowerReader.Dir).flatMap { name =>
      SysFile.read(s"${PowerReader.Dir}/$name/uevent").map { text =>
        PowerSupply.supply(name, PowerSupply.parseUevent(text))
      }
    }

object PowerReader:
  private val DefaultTickMs = 1000
  private val PollMs        = 5000
  private val Dir           = "/sys/class/power_supply"
