package core.sys.psi

/** `/proc/pressure/{cpu,memory,io,irq}`. */
enum Resource:
  case Cpu, Memory, Io, Irq

/** One `some`/`full` line's three rolling averages (percent) and cumulative stall time (microseconds). */
final case class PsiLine(avg10: Double, avg60: Double, avg300: Double, totalUs: Long)

/** A resource's `some`/`full` readings; `irq` (6.1+) has only `full`. */
final case class Pressure(resource: Resource, some: Option[PsiLine], full: Option[PsiLine])

/**
 * Pure parser for one `/proc/pressure/<resource>` file's text
 * (`admin-guide/pressure-stall-information.rst`): lines
 * `some|full avg10=… avg60=… avg300=… total=…`, keys in any order. A line
 * missing a key is dropped (R1 — never thrown on); no valid line -> `None`.
 */
object Psi:

  def parse(resource: Resource, text: String): Option[Pressure] =
    val some = parseLine(text, "some")
    val full = parseLine(text, "full")
    if some.isEmpty && full.isEmpty then None
    else Some(Pressure(resource, some, full))

  private def parseLine(text: String, prefix: String): Option[PsiLine] =
    text.linesIterator.find(_.startsWith(s"$prefix ")).flatMap(parseFields)

  private def parseFields(line: String): Option[PsiLine] =
    val kv = line.trim.split("\\s+").drop(1).flatMap { tok =>
      tok.split("=", 2) match
        case Array(k, v) => Some(k -> v)
        case _           => None
    }.toMap
    for
      avg10  <- kv.get("avg10").flatMap(_.toDoubleOption)
      avg60  <- kv.get("avg60").flatMap(_.toDoubleOption)
      avg300 <- kv.get("avg300").flatMap(_.toDoubleOption)
      total  <- kv.get("total").flatMap(_.toLongOption)
    yield PsiLine(avg10, avg60, avg300, total)
