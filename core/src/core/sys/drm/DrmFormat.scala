package core.sys.drm

/**
 * The `display` widget's compact and detail text, and the
 * `fields` map for the config format strings. Pure and total.
 */
object DrmFormat:

  private def idHex(g: Gpu): String = f"${g.vendorId & 0xFFFF}%04x:${g.deviceId & 0xFFFF}%04x"

  /** The sole connected output's name and mode; `N displays` for several; empty for none. */
  def compact(cs: List[Connector]): String =
    cs.filter(_.connected) match
      case Nil      => ""
      case c :: Nil => List(Some(c.name), c.preferredMode).flatten.mkString(" ")
      case many     => s"${many.size} displays"

  /**
   * One line per connected output (name, mode, EDID monitor name, dpms
   * on/off), then one line per GPU (card, vendor name, `vendorId:deviceId`,
   * driver, runtime-PM state) ordered boot-VGA first (design §Decided), a
   * hwmon line appended under a GPU line when [[Gpu.hwmon]] is set
   * (a soft link to hwmon — presence only, not its channel readings).
   */
  def detailLines(cs: List[Connector], gpus: List[Gpu]): List[String] =
    val connLines = cs.filter(_.connected).map { c =>
      val onOff = c.dpmsOn.map(on => if on then "on" else "off")
      List(Some(c.name), c.preferredMode, c.monitor, onOff).flatten.mkString(" ")
    }
    val gpuLines = gpus.sortBy(g => (if g.bootVga then 0 else 1, g.card)).flatMap { g =>
      val line = List(
        Some(g.card), Some(Gpu.vendorName(g.vendorId)), Some(idHex(g)), g.driver, g.runtime
      ).flatten.mkString(" ")
      line :: g.hwmon.map(h => s"  hwmon $h").toList
    }
    connLines ++ gpuLines

  /** The format-string keys: `count` connected outputs, `primary` the first connected name, `mode` its mode. */
  def fields(cs: List[Connector], gpus: List[Gpu]): Map[String, String] =
    val connected = cs.filter(_.connected)
    Map(
      "count"   -> connected.size.toString,
      "primary" -> connected.headOption.map(_.name).getOrElse(""),
      "mode"    -> connected.headOption.flatMap(_.preferredMode).getOrElse("")
    )
