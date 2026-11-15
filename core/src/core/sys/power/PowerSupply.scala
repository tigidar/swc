package core.sys.power

/** `/sys/class/power_supply` members' `TYPE=` values. */
enum SupplyType:
  case Battery, Mains, Usb, Ups, Wireless, Other

/**
 * One `/sys/class/power_supply/<name>/uevent` snapshot. `scopeDevice` is
 * `SCOPE=Device` (laptop UCSI port sources and peripheral HID batteries);
 * every µ-unit field keeps the kernel's own unit (µW, µWh, µAh, µA, µV) so
 * [[PowerMath]] can combine them without a lossy intermediate conversion.
 * `SERIAL_NUMBER` has no field here — never carried into the model (R1:
 * identifying data, same call as design §3's DMI serial exclusion).
 */
final case class Supply(
  name:            String,
  kind:            SupplyType,
  online:          Option[Boolean],
  status:          Option[String],
  scopeDevice:     Boolean,
  capacityPct:     Option[Int],
  powerUw:         Option[Long],
  energyNowUwh:    Option[Long],
  energyFullUwh:   Option[Long],
  energyDesignUwh: Option[Long],
  chargeNowUah:    Option[Long],
  currentNowUa:    Option[Long],
  voltageNowUv:    Option[Long],
  cycles:          Option[Int],
  model:           Option[String]
)

/**
 * Pure parser for one supply's `uevent` text (`ABI/testing/sysfs-class-power`).
 * R1: an unreadable or non-integer numeric field -> `None`, never thrown on.
 */
object PowerSupply:

  /**
   * `KEY=value` lines, `POWER_SUPPLY_` prefix stripped; a line without that
   * prefix or without `=` is dropped. Duplicate keys -> last wins (the laptop's
   * `BAT0` and `ADP1` both repeat `TYPE`).
   */
  def parseUevent(text: String): Map[String, String] =
    text.linesIterator.foldLeft(Map.empty[String, String]) { (acc, line) =>
      line.split("=", 2) match
        case Array(k, v) if k.startsWith("POWER_SUPPLY_") => acc + (k.stripPrefix("POWER_SUPPLY_") -> v)
        case _                                            => acc
    }

  /** Assemble one [[Supply]] from its `uevent`'s parsed key/value map (see [[parseUevent]]). */
  def supply(name: String, kv: Map[String, String]): Supply =
    def str(k: String): Option[String]  = kv.get(k).map(_.trim).filter(_.nonEmpty)
    def long(k: String): Option[Long]    = str(k).flatMap(_.toLongOption)
    def int(k: String): Option[Int]      = str(k).flatMap(_.toIntOption)
    def bool01(k: String): Option[Boolean] = long(k).map(_ != 0L)

    Supply(
      name            = name,
      kind            = typeOf(str("TYPE")),
      online          = bool01("ONLINE"),
      status          = str("STATUS"),
      scopeDevice     = str("SCOPE").contains("Device"),
      capacityPct     = int("CAPACITY"),
      powerUw         = long("POWER_NOW"),
      energyNowUwh    = long("ENERGY_NOW"),
      energyFullUwh   = long("ENERGY_FULL"),
      energyDesignUwh = long("ENERGY_FULL_DESIGN"),
      chargeNowUah    = long("CHARGE_NOW"),
      currentNowUa    = long("CURRENT_NOW"),
      voltageNowUv    = long("VOLTAGE_NOW"),
      cycles          = int("CYCLE_COUNT"),
      model           = str("MODEL_NAME")
    )

  private def typeOf(v: Option[String]): SupplyType = v match
    case Some("Battery")  => SupplyType.Battery
    case Some("Mains")    => SupplyType.Mains
    case Some("USB")      => SupplyType.Usb
    case Some("UPS")      => SupplyType.Ups
    case Some("Wireless") => SupplyType.Wireless
    case _                => SupplyType.Other

/**
 * Peripheral vs. port classification, and the AC
 * aggregate. `SCOPE=Device` alone misclassifies USB-C port sources
 * (measured on the laptop) -- a peripheral additionally needs `TYPE=Battery`.
 */
object PowerClass:

  /** A `Battery` supply scoped to a device, not the system (a HID mouse/keyboard battery). */
  def peripheral(s: Supply): Boolean = s.kind == SupplyType.Battery && s.scopeDevice
  def peripherals(ss: List[Supply]): List[Supply] = ss.filter(peripheral)

  /** A `Usb` supply scoped to a device -- a UCSI port source on the laptop, not a peripheral. */
  def port(s: Supply): Boolean = s.kind == SupplyType.Usb && s.scopeDevice
  def ports(ss: List[Supply]): List[Supply] = ss.filter(port)

  /** The laptop's own battery/batteries -- `Battery`, not device-scoped. */
  def systemBatteries(ss: List[Supply]): List[Supply] =
    ss.filter(s => s.kind == SupplyType.Battery && !s.scopeDevice)

  /** Any system-level `Mains`/`Usb` supply online; `None` when no such supply exists at all. */
  def acOnline(ss: List[Supply]): Option[Boolean] =
    val candidates = ss.filter(s => (s.kind == SupplyType.Mains || s.kind == SupplyType.Usb) && !s.scopeDevice)
    if candidates.isEmpty then None else Some(candidates.exists(_.online.contains(true)))
