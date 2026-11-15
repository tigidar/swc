package core.sys.psi

/**
 * The `pressure` widget's compact and detail text, and
 * the `fields` map for the config format strings. Pure and total.
 */
object PsiFormat:

  private val CompactResources = Set(Resource.Cpu, Resource.Memory, Resource.Io)

  /** `psi 3%` — the maximum `some.avg10` over cpu/memory/io, rounded half-up; no reading -> `""` (zero width). */
  def compact(ps: List[Pressure]): String =
    maxSomeAvg10(ps) match
      case None    => ""
      case Some(v) => s"psi ${math.round(v)}%"

  /**
   * One line per resource, in input order: `<name>  some a10 a60 a300[ full a10 a60 a300]`.
   * `cpu`'s `full` (always 0 at system level) and `irq`'s missing `some` are
   * never shown — only the reading each resource actually carries.
   */
  def detailLines(ps: List[Pressure]): List[String] = ps.map(detailLine)

  /** The format-string keys: `cpu`/`memory`/`io` -> that resource's `some.avg10`, rounded; absent -> `"0"`. */
  def fields(ps: List[Pressure]): Map[String, String] =
    def avg10Of(r: Resource): String =
      ps.find(_.resource == r).flatMap(_.some).map(l => math.round(l.avg10).toString).getOrElse("0")
    Map("cpu" -> avg10Of(Resource.Cpu), "memory" -> avg10Of(Resource.Memory), "io" -> avg10Of(Resource.Io))

  /** The maximum `some.avg10` over cpu/memory/io ([[compact]]'s metric; reused by [[PsiWidget]]'s colour threshold). */
  def maxSomeAvg10(ps: List[Pressure]): Option[Double] =
    ps.filter(p => CompactResources.contains(p.resource)).flatMap(_.some).map(_.avg10) match
      case Nil  => None
      case avgs => Some(avgs.max)

  private def detailLine(p: Pressure): String =
    val name = resourceName(p.resource)
    val parts = p.resource match
      case Resource.Cpu => p.some.map(fmtPart("some", _)).toList
      case Resource.Irq => p.full.map(fmtPart("full", _)).toList
      case _            => p.some.map(fmtPart("some", _)).toList ++ p.full.map(fmtPart("full", _)).toList
    f"$name%-8s${parts.mkString(" ")}"

  private def fmtPart(label: String, l: PsiLine): String =
    f"$label ${l.avg10}%.2f ${l.avg60}%.2f ${l.avg300}%.2f"

  private def resourceName(r: Resource): String = r match
    case Resource.Cpu    => "cpu"
    case Resource.Memory => "memory"
    case Resource.Io     => "io"
    case Resource.Irq    => "irq"
