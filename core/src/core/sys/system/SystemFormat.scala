package core.sys.system

/**
 * The `system` widget's compact and detail text, and the
 * `fields` map for the config format strings. Pure and total.
 */
object SystemFormat:

  /** [[Uptime.format]], or `""` (zero width) when uptime is absent. */
  def compact(i: SystemInfo): String = i.uptimeS.fold("")(Uptime.format)

  /**
   * `host <name>`, `kernel <release>[ <osType>]`, `os <pretty name>`,
   * `model <vendor>[ <version-or-name>]`, `bios <version>`, `boot <uuid>`,
   * `tainted: <flag>[, <flag>...]` (only when non-zero) — in that order;
   * an absent input drops its line.
   */
  def detailLines(i: SystemInfo): List[String] =
    List(
      i.hostname.map(h => s"host $h"),
      kernelLine(i),
      i.os.map(o => s"os $o"),
      modelLine(i),
      i.bios.map(b => s"bios $b"),
      i.bootId.map(b => s"boot $b"),
      taintedLine(i)
    ).flatten

  /** The format-string keys: `uptime`, `host`, `kernel`, `os`, `model`; absent -> `""`. */
  def fields(i: SystemInfo): Map[String, String] =
    Map(
      "uptime" -> compact(i),
      "host"   -> i.hostname.getOrElse(""),
      "kernel" -> i.kernel.getOrElse(""),
      "os"     -> i.os.getOrElse(""),
      "model"  -> modelValue(i).getOrElse("")
    )

  private def kernelLine(i: SystemInfo): Option[String] =
    i.kernel.map(k => s"kernel $k${i.osType.fold("")(t => s" $t")}")

  private def modelValue(i: SystemInfo): Option[String] =
    val variant = i.productVersion.orElse(i.product)
    (i.vendor, variant) match
      case (Some(v), Some(p)) => Some(s"$v $p")
      case (Some(v), None)    => Some(v)
      case (None, Some(p))    => Some(p)
      case (None, None)       => None

  private def modelLine(i: SystemInfo): Option[String] = modelValue(i).map(v => s"model $v")

  private def taintedLine(i: SystemInfo): Option[String] =
    i.tainted.filter(_ != 0).map(Tainted.flags).filter(_.nonEmpty).map(fs => s"tainted: ${fs.mkString(", ")}")
