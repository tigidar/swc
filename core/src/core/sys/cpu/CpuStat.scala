package core.sys.cpu

/**
 * One line of `/proc/stat`'s `cpu`/`cpuN` table, in jiffies.
 * `guest`/`guest_nice` (kernel ≥ 2.6.24/2.6.33) are already counted inside
 * `user`/`nice` (`cpuacct`, `proc.rst`) and are deliberately not kept here —
 * adding them again would double-count.
 */
final case class CpuTimes(
  user:    Long,
  nice:    Long,
  system:  Long,
  idle:    Long,
  iowait:  Long,
  irq:     Long,
  softirq: Long,
  steal:   Long
)

/**
 * One `/proc/stat` read: the aggregate `cpu` line, the per-core `cpuN`
 * lines, and the `procs_running`/`procs_blocked`/`processes`/`ctxt`/`btime`
 * keys from the same file (S1, S2 of
 * the system-data inventory design).
 */
final case class StatSample(
  total:        CpuTimes,
  cores:        Map[Int, CpuTimes],
  procsRunning: Option[Int],
  procsBlocked: Option[Int],
  forks:        Option[Long],
  ctxt:         Option[Long],
  btime:        Option[Long]
)

/**
 * `/proc/stat` parser. Pure and total: any line this
 * kernel's format does not match is dropped, never thrown on (R1).
 */
object CpuStat:

  /**
   * `None` iff the file has no aggregate `cpu ` line. `cpuN` lines with
   * fewer than 4 numeric fields are dropped (hotplug-offline cores can
   * print a bare `cpuN` with no numbers at all). `intr`/`softirq` are
   * matched by prefix only, never split — those lines carry hundreds of
   * fields and this parser has no use for any of them.
   */
  def parse(text: String): Option[StatSample] =
    var total:        Option[CpuTimes]    = None
    var cores                             = Map.empty[Int, CpuTimes]
    var procsRunning: Option[Int]         = None
    var procsBlocked: Option[Int]         = None
    var forks:        Option[Long]        = None
    var ctxt:         Option[Long]        = None
    var btime:        Option[Long]        = None

    text.linesIterator.foreach { line =>
      if line.startsWith("cpu") then
        val tokens = line.trim.split("\\s+").toList
        tokens match
          case "cpu" :: rest => total = parseCpuTimes(rest)
          case label :: rest if isCoreLabel(label) =>
            parseCpuTimes(rest).foreach(ct => cores += coreIndex(label) -> ct)
          case _ => ()
      else if line.startsWith("intr") || line.startsWith("softirq") then ()
      else
        keyValue(line, "procs_running").foreach(v => procsRunning = v.toIntOption)
        keyValue(line, "procs_blocked").foreach(v => procsBlocked = v.toIntOption)
        keyValue(line, "processes").foreach(v => forks = v.toLongOption)
        keyValue(line, "ctxt").foreach(v => ctxt = v.toLongOption)
        keyValue(line, "btime").foreach(v => btime = v.toLongOption)
    }

    total.map(StatSample(_, cores, procsRunning, procsBlocked, forks, ctxt, btime))

  private def isCoreLabel(label: String): Boolean =
    label.length > 3 && label.startsWith("cpu") && label.drop(3).forall(_.isDigit)

  private def coreIndex(label: String): Int = label.drop(3).toInt

  /** First 8 numeric fields become [[CpuTimes]] (missing → 0); any extra field (`guest`, `guest_nice`) is read and ignored. */
  private def parseCpuTimes(rest: List[String]): Option[CpuTimes] =
    val parsed = rest.map(_.toLongOption)
    if parsed.length < 4 || parsed.exists(_.isEmpty) then None
    else
      val xs = parsed.map(_.get)
      def at(i: Int): Long = if i < xs.length then xs(i) else 0L
      Some(CpuTimes(at(0), at(1), at(2), at(3), at(4), at(5), at(6), at(7)))

  /** `line`'s value when it starts with `key` followed by whitespace; `None` otherwise — no split. */
  private def keyValue(line: String, key: String): Option[String] =
    if line.startsWith(key) && line.length > key.length && line(key.length).isWhitespace
    then Some(line.substring(key.length).trim)
    else None
