package core.sys.power

/**
 * The derived quantities neither `uevent` field carries
 * directly. All µ-unit products cancel without an intermediate rounding
 * step (µAh·µV / 1e12 = Ah·V = Wh), same discipline as [[PowerSupply]]
 * keeping every field in its kernel unit.
 */
object PowerMath:

  /** Instantaneous draw in watts: `powerUw` directly, else `currentNowUa × voltageNowUv`. */
  def drawW(s: Supply): Option[Double] =
    s.powerUw.map(_ / 1e6).orElse(for
      i <- s.currentNowUa
      v <- s.voltageNowUv
    yield (i.toDouble * v.toDouble) / 1e12)

  /** `energyNowUwh` directly, else `chargeNowUah × voltageNowUv` (the charge_* µAh variant). */
  private def energyNowWh(s: Supply): Option[Double] =
    s.energyNowUwh.map(_ / 1e6).orElse(for
      c <- s.chargeNowUah
      v <- s.voltageNowUv
    yield (c.toDouble * v.toDouble) / 1e12)

  /**
   * Hours to empty (`Discharging`: `energy_now / power`) or to full
   * (`Charging`: `(energy_full − energy_now) / power`); any other status,
   * or `power` zero/unknown, -> `None`.
   */
  def hoursLeft(s: Supply): Option[Double] =
    drawW(s).filter(_ > 0.0).flatMap { power =>
      s.status match
        case Some("Discharging") => energyNowWh(s).map(_ / power)
        case Some("Charging") =>
          for
            full <- s.energyFullUwh.map(_ / 1e6)
            now  <- energyNowWh(s)
          yield (full - now) / power
        case _ => None
    }

  /** `energy_full / energy_full_design`, percent; `> 100` allowed (laptop: 65.64 / 65.00 Wh = 101%). */
  def healthPct(s: Supply): Option[Int] =
    for
      full   <- s.energyFullUwh
      design <- s.energyDesignUwh if design != 0L
    yield math.round(full.toDouble / design.toDouble * 100.0).toInt
