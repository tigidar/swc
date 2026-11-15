package core.sys.hwmon

/**
 * The `hwmon` widget's compact and detail text, and the
 * `fields` map for the config format strings. Pure and total.
 */
object HwmonFormat:

  private def fans(chips: List[Chip]): List[Channel] =
    chips.flatMap(_.channels).filter(_.kind == ChanKind.Fan)

  /** The highest `Fan` channel's RPM (`2400 rpm`); no fan channel anywhere -> `""` (zero width, the laptop's case). */
  def compact(chips: List[Chip]): String =
    fans(chips).maxByOption(_.value: Long).map(HwmonUnits.display).getOrElse("")

  /** One header per chip (its sysfs `name`), then one indented line per channel, in channel order. */
  def detailLines(chips: List[Chip]): List[String] =
    chips.flatMap { c =>
      c.name :: c.channels.map(ch => s"  ${HwmonUnits.name(ch)}  ${HwmonUnits.display(ch)}")
    }

  /**
   * The DRM card name whose `device` link resolves to the same path as
   * `chip`'s (design §2 S16): a discrete GPU's hwmon chip (amdgpu, nouveau,
   * xe, discrete i915) is associated to its card this way; integrated i915
   * and the proprietary NVIDIA driver register no hwmon chip, so this is
   * `None` on the laptop.
   */
  def gpuOf(chip: Chip, drmCards: Map[String, String]): Option[String] =
    chip.devicePath.flatMap(dp => drmCards.find(_._2 == dp).map(_._1))

  /** The format-string keys: `fan` the highest fan RPM (`"0"` with none), `fans` the fan-channel count. */
  def fields(chips: List[Chip]): Map[String, String] =
    val fs = fans(chips)
    Map("fan" -> fs.map(_.value).maxOption.getOrElse(0L).toString, "fans" -> fs.size.toString)
