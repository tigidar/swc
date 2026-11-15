package core.sys.cpufreq

/**
 * One `cpufreq/policyN` directory's attribute files (S4 of
 * the system-data inventory design). `curKHz`/
 * `minKHz`/`maxKHz` are `scaling_{cur,min,max}_freq` in kHz; `epp` is
 * `energy_performance_preference`, present only on `intel_pstate`/
 * `amd-pstate` (design §4) — `None` elsewhere, never a fault.
 */
final case class Policy(
  id:       Int,
  curKHz:   Option[Long],
  minKHz:   Option[Long],
  maxKHz:   Option[Long],
  governor: Option[String],
  driver:   Option[String],
  epp:      Option[String]
)

/**
 * `cpufreq` policy parsing. Policies, not CPUs
 * (Decided) — `policyN` is the unit the kernel scales; shared-policy
 * `cpuN/cpufreq` links are never read.
 */
object CpuFreq:
  val CurFreqKey = "scaling_cur_freq"
  val MinFreqKey = "scaling_min_freq"
  val MaxFreqKey = "scaling_max_freq"
  val GovernorKey = "scaling_governor"
  val DriverKey = "scaling_driver"
  val EppKey = "energy_performance_preference"

  /** `policy12` → `Some(12)`; any other directory name (including a bare `policy`) → `None`. */
  def policyId(dirName: String): Option[Int] =
    if dirName.startsWith("policy") then dirName.drop(6).toIntOption else None

  /**
   * `bodies` keyed by the attribute file names above; an absent key, an
   * absent/empty body, or (for the frequency fields) a non-integer body
   * yields `None` for that field. Word bodies (`governor`/`driver`/`epp`)
   * are trimmed.
   */
  def policy(id: Int, bodies: Map[String, Option[String]]): Policy =
    def word(key: String): Option[String] =
      bodies.get(key).flatten.map(_.trim).filter(_.nonEmpty)
    def freq(key: String): Option[Long] =
      word(key).flatMap(_.toLongOption)

    Policy(
      id,
      freq(CurFreqKey),
      freq(MinFreqKey),
      freq(MaxFreqKey),
      word(GovernorKey),
      word(DriverKey),
      word(EppKey)
    )
