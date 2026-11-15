package core.sys.cpufreq

/**
 * The `cpufreq` widget's compact and detail text, and
 * its `fields` map for the format strings. Pure and total.
 */
object CpuFreqFormat:

  /** Mean of the defined `curKHz` as GHz, one decimal (`1.9 GHz`); no defined value → `""` (zero width). */
  def compact(ps: List[Policy]): String =
    meanCurGHz(ps) match
      case Some(ghz) => s"${fmt1(ghz)} GHz"
      case None      => ""

  /**
   * `max 4.5 GHz` (max of `maxKHz`), `governor powersave`, `driver
   * intel_pstate`, `epp balance_performance` (each only when all defined
   * values agree, else `governor mixed`), then `policyN 1.91 GHz` sorted
   * by id. A line's input missing entirely drops that line.
   */
  def detailLines(ps: List[Policy]): List[String] =
    val maxLine = ps.flatMap(_.maxKHz) match
      case Nil => None
      case xs  => Some(s"max ${fmt1(khzToGHz(xs.max.toDouble))} GHz")

    val policyLines = ps.sortBy(_.id).flatMap { p =>
      p.curKHz.map(khz => s"policy${p.id} ${fmt2(khzToGHz(khz.toDouble))} GHz")
    }

    List(
      maxLine,
      agreementLine("governor", ps.map(_.governor)),
      agreementLine("driver", ps.map(_.driver)),
      agreementLine("epp", ps.map(_.epp))
    ).flatten ++ policyLines

  /** The format-string substitution keys; a key is present only when its input is. */
  def fields(ps: List[Policy]): Map[String, String] =
    val maxGhz = ps.flatMap(_.maxKHz) match
      case Nil => None
      case xs  => Some(fmt1(khzToGHz(xs.max.toDouble)))

    List(
      "ghz"      -> meanCurGHz(ps).map(fmt1),
      "max_ghz"  -> maxGhz,
      "governor" -> agreementValue(ps.map(_.governor))
    ).collect { case (k, Some(v)) => k -> v }.toMap

  private def meanCurGHz(ps: List[Policy]): Option[Double] =
    ps.flatMap(_.curKHz) match
      case Nil  => None
      case khzs => Some(khzToGHz(khzs.sum.toDouble / khzs.length))

  private def khzToGHz(khz: Double): Double = khz / 1e6

  private def fmt1(ghz: Double): String = f"$ghz%.1f"
  private def fmt2(ghz: Double): String = f"$ghz%.2f"

  /** `None` when no policy defines `values`' field; the common value when every defined one agrees; `"$label mixed"` otherwise. */
  private def agreementLine(label: String, values: List[Option[String]]): Option[String] =
    agreementValue(values).map(v => s"$label $v")

  private def agreementValue(values: List[Option[String]]): Option[String] =
    values.flatten.distinct match
      case Nil       => None
      case v :: Nil  => Some(v)
      case _         => Some("mixed")
