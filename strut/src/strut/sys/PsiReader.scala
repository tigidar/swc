package strut.sys

import core.sys.psi.{Psi, Pressure, Resource}

/**
 * `/proc/pressure/{cpu,memory,io,irq}` through
 * [[SysFile]] every 2 s (design §2 S10) — each file's `avg10`/`avg60`/
 * `avg300` is the kernel's own rolling average, an instantaneous reading
 * like [[DiskReader]]'s `statvfs`, not a counter needing a delta; same
 * "own cadence, gated internally" shape, decoupled from
 * [[strut.Main.TickMs]]. A read error (the file absent — `CONFIG_PSI=n`
 * or `psi=0` — or an `EOPNOTSUPP`/parse failure) omits that resource, not
 * the whole reading (R1).
 */
final class PsiReader(tickMs: Int = PsiReader.DefaultTickMs):
  private var elapsedMs                 = 0
  private var pressures: List[Pressure] = Nil
  private var first                     = true

  def poll(force: Boolean = false): List[Pressure] =
    if first || force then
      first = false
      elapsedMs = 0
      pressures = readAll()
    else
      elapsedMs += tickMs
      if elapsedMs >= PsiReader.PollMs then
        elapsedMs = 0
        pressures = readAll()
    pressures

  private def readAll(): List[Pressure] =
    PsiReader.Files.flatMap { case (resource, path) =>
      SysFile.read(path).flatMap(Psi.parse(resource, _))
    }

object PsiReader:
  private val DefaultTickMs = 1000
  private val PollMs        = 2000

  private val Files = List(
    Resource.Cpu    -> "/proc/pressure/cpu",
    Resource.Memory -> "/proc/pressure/memory",
    Resource.Io     -> "/proc/pressure/io",
    Resource.Irq    -> "/proc/pressure/irq"
  )
