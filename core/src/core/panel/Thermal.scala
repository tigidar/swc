package core.panel

import scala.math.BigDecimal.RoundingMode

/** What a thermal zone's `type` name identifies. */
enum ThermalKind:
  case Cpu, Skin, Mem, Disk, Policy, Other

/** Colour-class bucket for a reading — `Cpu` only; every other kind is `Neutral`. */
enum ThermalLevel:
  case Normal, Warm, Hot, Neutral

/** One `/sys/class/thermal/thermal_zone*` zone — temperature-widget design R4's model verbatim. */
final case class ThermalReading(name: String, milliDegrees: Int, kind: ThermalKind, ok: Boolean)

/**
 * Classifier, formatter and CPU thresholds for thermal zones (temperature-widget
 * design R1/R2/R4). Reading sysfs, the poll timer and rendering are the imperative shell's
 * concern; everything here is pure and total.
 */
object Thermal:

  /**
   * `type` name → [[ThermalKind]] (input trimmed): `x86_pkg_temp` / `TCPU*` →
   * `Cpu`; `TSKN` → `Skin`; `MEM*` / `TMEM` → `Mem`; `NGFF` → `Disk`;
   * `INT3400 Thermal` → `Policy`; anything else → `Other`.
   */
  def classify(typeName: String): ThermalKind =
    val t = typeName.trim
    if t == "x86_pkg_temp" || t.startsWith("TCPU") then ThermalKind.Cpu
    else if t == "TSKN" then ThermalKind.Skin
    else if t.startsWith("MEM") || t == "TMEM" then ThermalKind.Mem
    else if t == "NGFF" then ThermalKind.Disk
    else if t == "INT3400 Thermal" then ThermalKind.Policy
    else ThermalKind.Other

  /**
   * One zone from its `type` and `temp` sysfs bodies. An absent `type` renders
   * name `?` and kind `Other`; an absent, empty or non-integer `temp` is
   * `ok = false` (R1 "skip unreadable / non-integer reads").
   */
  def reading(typeName: Option[String], tempBody: Option[String]): ThermalReading =
    val name = typeName.map(_.trim).getOrElse("?")
    val kind = typeName.map(classify).getOrElse(ThermalKind.Other)
    val milli = parseTemp(tempBody)
    ThermalReading(name, milli.getOrElse(0), kind, ok = milli.isDefined)

  private def parseTemp(tempBody: Option[String]): Option[Int] =
    tempBody.map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption)

  /** One line per reading, `name  55°C` or `name  no reading`; `Policy` readings last. */
  def detailLines(rs: List[ThermalReading]): List[String] =
    val (policy, rest) = rs.partition(_.kind == ThermalKind.Policy)
    (rest ++ policy).map(formatLine)

  private def formatLine(r: ThermalReading): String =
    val value = if r.ok then s"${displayDegrees(r.milliDegrees)}°C" else "no reading"
    s"${r.name}  $value"

  /** The first `ok` `Cpu` reading as `55°C`; none → `no reading`. `Policy` is never selected. */
  def compact(rs: List[ThermalReading]): String =
    rs.find(r => r.ok && r.kind == ThermalKind.Cpu) match
      case Some(r) => s"${displayDegrees(r.milliDegrees)}°C"
      case None    => "no reading"

  /** `milliDegrees / 1000.0` rounded half-up to an integer; negative values allowed. */
  private def displayDegrees(milliDegrees: Int): BigInt =
    BigDecimal(milliDegrees, 3).setScale(0, RoundingMode.HALF_UP).toBigInt

  /** `Cpu` → `Normal` `< 70 °C`, `Warm` `< 85 °C`, `Hot` `>= 85 °C`; every other kind or `!ok` → `Neutral`. */
  def level(r: ThermalReading): ThermalLevel =
    if !r.ok || r.kind != ThermalKind.Cpu then ThermalLevel.Neutral
    else if r.milliDegrees < 70000 then ThermalLevel.Normal
    else if r.milliDegrees < 85000 then ThermalLevel.Warm
    else ThermalLevel.Hot
