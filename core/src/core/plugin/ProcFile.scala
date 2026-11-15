package core.plugin

/**
 * The closed enum of `/proc` root files a `strut:widget/procfs`
 * import may name — the inventory's seven (`system-data-inventory` §6 point
 * 3): files that carry no per-process data, unlike the rest of `/proc`
 * ([[PreopenPolicy]]'s own `environ` refusal). Defined here (`core.plugin`,
 * not the host import itself) because [[core.panel.Policy]]
 * caps a set of these, apart from the host import that reads them.
 */
enum ProcFile:
  case Stat, Meminfo, Loadavg, Uptime, Swaps, Diskstats, Mountinfo

object ProcFile:

  private val names = Map(
    Stat -> "stat", Meminfo -> "meminfo", Loadavg -> "loadavg", Uptime -> "uptime",
    Swaps -> "swaps", Diskstats -> "diskstats", Mountinfo -> "mountinfo"
  )

  def parse(s: String): Option[ProcFile] = names.find(_._2 == s).map(_._1)

  def name(f: ProcFile): String = names(f)

  /**
   * The fixed host path behind each case — the only paths the
   * `procfs` import ever opens. `mountinfo` is strut's own mount view
   * (`/proc/self/mountinfo`); the rest sit at the `/proc` root.
   */
  def path(f: ProcFile): String = f match
    case Mountinfo => "/proc/self/mountinfo"
    case other     => s"/proc/${names(other)}"

