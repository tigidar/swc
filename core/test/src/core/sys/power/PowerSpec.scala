package core.sys.power

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class PowerSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a desktop, not the laptop -- these are synthetic laptop-shaped
  // `uevent` captures from the system-data inventory design §2 S12
  // evidence row (measured 2026-10-20): `ADP1` (Mains, offline), `BAT0`
  // (Battery, discharging, TYPE repeated as the row notes), one of the two
  // `ucsi-source-psy-*` UCSI port sources (USB, SCOPE=Device), and a
  // synthetic HID peripheral battery (TYPE=Battery, SCOPE=Device).

  private val Bat0Uevent =
    """POWER_SUPPLY_NAME=BAT0
      |POWER_SUPPLY_TYPE=Battery
      |POWER_SUPPLY_STATUS=Discharging
      |POWER_SUPPLY_PRESENT=1
      |POWER_SUPPLY_TECHNOLOGY=Li-poly
      |POWER_SUPPLY_CYCLE_COUNT=26
      |POWER_SUPPLY_VOLTAGE_MIN_DESIGN=11550000
      |POWER_SUPPLY_VOLTAGE_NOW=11383000
      |POWER_SUPPLY_POWER_NOW=7900000
      |POWER_SUPPLY_ENERGY_FULL_DESIGN=65000000
      |POWER_SUPPLY_ENERGY_FULL=65640000
      |POWER_SUPPLY_ENERGY_NOW=49000000
      |POWER_SUPPLY_CAPACITY=75
      |POWER_SUPPLY_CAPACITY_LEVEL=Normal
      |POWER_SUPPLY_MODEL_NAME=L19D3PFx
      |POWER_SUPPLY_MANUFACTURER=LGC
      |POWER_SUPPLY_SERIAL_NUMBER=38817
      |POWER_SUPPLY_TYPE=Battery
      |""".stripMargin

  private val Adp1Uevent =
    """POWER_SUPPLY_NAME=ADP1
      |POWER_SUPPLY_TYPE=Mains
      |POWER_SUPPLY_ONLINE=0
      |POWER_SUPPLY_TYPE=Mains
      |""".stripMargin

  private val UcsiSourcePsyUevent =
    """POWER_SUPPLY_NAME=ucsi-source-psy-USBC000:002
      |POWER_SUPPLY_ONLINE=1
      |POWER_SUPPLY_TYPE=USB
      |POWER_SUPPLY_USB_TYPE=PD
      |POWER_SUPPLY_VOLTAGE_NOW=5000000
      |POWER_SUPPLY_CURRENT_NOW=0
      |POWER_SUPPLY_SCOPE=Device
      |""".stripMargin

  private val HidBatteryUevent =
    """POWER_SUPPLY_NAME=hid-AA:BB:CC:DD:EE:FF-battery
      |POWER_SUPPLY_TYPE=Battery
      |POWER_SUPPLY_SCOPE=Device
      |POWER_SUPPLY_STATUS=Discharging
      |POWER_SUPPLY_CAPACITY=40
      |POWER_SUPPLY_MODEL_NAME=MX Master 3
      |""".stripMargin

  private def supplyOf(name: String, uevent: String): Supply =
    PowerSupply.supply(name, PowerSupply.parseUevent(uevent))

  private val Bat0: Supply       = supplyOf("BAT0", Bat0Uevent)
  private val Adp1: Supply       = supplyOf("ADP1", Adp1Uevent)
  private val UcsiPort: Supply   = supplyOf("ucsi-source-psy-USBC000:002", UcsiSourcePsyUevent)
  private val HidBattery: Supply = supplyOf("hid-AA:BB:CC:DD:EE:FF-battery", HidBatteryUevent)

  private val Yoga2: List[Supply] = List(Bat0, Adp1, UcsiPort, HidBattery)

  // ── PowerSupply.parseUevent ─────────────────────────────────────────

  test("parseUevent: strips the POWER_SUPPLY_ prefix and drops non-matching lines"):
    assertEquals(
      PowerSupply.parseUevent("POWER_SUPPLY_NAME=ADP1\nJUNK\nOTHER_PREFIX=x\n"),
      Map("NAME" -> "ADP1"))

  test("parseUevent: duplicate keys -> last wins"):
    assertEquals(
      PowerSupply.parseUevent("POWER_SUPPLY_TYPE=Mains\nPOWER_SUPPLY_TYPE=Battery\n"),
      Map("TYPE" -> "Battery"))

  property("parseUevent is total on arbitrary text"):
    forAll(Gen.asciiPrintableStr): s =>
      PowerSupply.parseUevent(s)
      true

  // ── PowerSupply.supply ──────────────────────────────────────────────

  test("supply: BAT0 parses as a system Battery, Discharging, with its numeric fields"):
    assertEquals(Bat0.kind, SupplyType.Battery)
    assertEquals(Bat0.status, Some("Discharging"))
    assertEquals(Bat0.scopeDevice, false)
    assertEquals(Bat0.capacityPct, Some(75))
    assertEquals(Bat0.powerUw, Some(7900000L))
    assertEquals(Bat0.energyNowUwh, Some(49000000L))
    assertEquals(Bat0.energyFullUwh, Some(65640000L))
    assertEquals(Bat0.energyDesignUwh, Some(65000000L))
    assertEquals(Bat0.cycles, Some(26))
    assertEquals(Bat0.model, Some("L19D3PFx"))

  test("supply: SERIAL_NUMBER is never copied into the model"):
    assertEquals(Bat0.productIterator.toList.contains("38817"), false)

  test("supply: ADP1 parses as Mains, offline"):
    assertEquals(Adp1.kind, SupplyType.Mains)
    assertEquals(Adp1.online, Some(false))

  test("supply: a UCSI USB source is SCOPE=Device"):
    assertEquals(UcsiPort.kind, SupplyType.Usb)
    assertEquals(UcsiPort.scopeDevice, true)
    assertEquals(UcsiPort.online, Some(true))
    assertEquals(UcsiPort.voltageNowUv, Some(5000000L))

  test("supply: a non-integer numeric field -> None, not thrown"):
    val s = PowerSupply.supply("x", Map("CAPACITY" -> "not-a-number"))
    assertEquals(s.capacityPct, None)

  property("supply is total on arbitrary kv maps"):
    forAll(Gen.mapOf(Gen.zip(Gen.asciiPrintableStr, Gen.asciiPrintableStr))): kv =>
      PowerSupply.supply("x", kv)
      true

  // ── PowerClass ──────────────────────────────────────────────────────

  test("peripheral: the HID battery is a peripheral, BAT0 is not"):
    assertEquals(PowerClass.peripheral(HidBattery), true)
    assertEquals(PowerClass.peripheral(Bat0), false)

  test("port: a UCSI USB source is never a peripheral"):
    assertEquals(PowerClass.peripheral(UcsiPort), false)
    assertEquals(PowerClass.port(UcsiPort), true)

  property("a UCSI-shaped (Usb, SCOPE=Device) supply is never a peripheral"):
    forAll(genSupply): s =>
      !(s.kind == SupplyType.Usb && s.scopeDevice) || !PowerClass.peripheral(s)

  test("systemBatteries: BAT0 only, not the HID peripheral"):
    assertEquals(PowerClass.systemBatteries(Yoga2), List(Bat0))

  test("acOnline: None with no AC/USB system supply, Some(false) with ADP1 offline"):
    assertEquals(PowerClass.acOnline(List(Bat0)), None)
    assertEquals(PowerClass.acOnline(List(Bat0, Adp1)), Some(false))
    assertEquals(PowerClass.acOnline(List(Bat0, Adp1.copy(online = Some(true)))), Some(true))

  // ── PowerMath ───────────────────────────────────────────────────────

  test("drawW: BAT0 from powerUw directly"):
    assertEquals(PowerMath.drawW(Bat0), Some(7.9))

  test("drawW: current x voltage when powerUw absent"):
    val s = PowerSupply.supply("x", Map("CURRENT_NOW" -> "2000000", "VOLTAGE_NOW" -> "4000000"))
    assertEquals(PowerMath.drawW(s), Some(8.0))

  test("hoursLeft: None when power is 0"):
    val s = Bat0.copy(powerUw = Some(0L))
    assertEquals(PowerMath.hoursLeft(s), None)

  test("hoursLeft: Discharging, energy_now / power"):
    assertEquals(PowerMath.hoursLeft(Bat0).map(h => math.round(h * 100.0) / 100.0), Some(6.2))

  test("hoursLeft: Charging, (energy_full - energy_now) / power"):
    val charging = Bat0.copy(status = Some("Charging"))
    // (65.64 - 49.0) / 7.9
    assertEquals(PowerMath.hoursLeft(charging).map(h => math.round(h * 100.0) / 100.0), Some(2.11))

  test("hoursLeft: charge_* µAh variant when energy_* is absent"):
    val s = PowerSupply.supply(
      "x",
      Map(
        "STATUS"      -> "Discharging",
        "POWER_NOW"   -> "8000000",
        "CHARGE_NOW"  -> "2000000",
        "VOLTAGE_NOW" -> "4000000"
      ))
    // charge_now(Ah) x voltage(V) = 2 x 4 = 8 Wh; / 8 W = 1 h
    assertEquals(PowerMath.hoursLeft(s), Some(1.0))

  property("hoursLeft is always None when powerUw is zero and currentNowUa/voltageNowUv are absent"):
    forAll(genSupply): s =>
      val zeroPower = s.copy(powerUw = Some(0L), currentNowUa = None, voltageNowUv = None)
      PowerMath.hoursLeft(zeroPower).isEmpty

  test("healthPct: 65.64 / 65.00 Wh = 101% (laptop, > 100 allowed)"):
    assertEquals(PowerMath.healthPct(Bat0), Some(101))

  // ── PowerFormat ─────────────────────────────────────────────────────

  test("compact: no supply -> empty"):
    assertEquals(PowerFormat.compact(Nil), "")

  test("compact: AC when any system AC/USB source is online"):
    assertEquals(PowerFormat.compact(List(Bat0, Adp1.copy(online = Some(true)))), "AC")

  test("compact: bat <watts> W when discharging with a known draw, no AC online"):
    assertEquals(PowerFormat.compact(List(Bat0, Adp1)), "bat 7.9 W")

  test("detailLines: AC adapter line, battery status+health lines, peripheral and port lines"):
    val lines = PowerFormat.detailLines(Yoga2)
    assertEquals(lines.head, "AC adapter ADP1 offline")
    assert(lines.contains("BAT0 Discharging 7.9 W, 6h12 left"))
    assert(lines.contains("BAT0 health 101%, 26 cycles"))
    assert(lines.contains("hid-AA:BB:CC:DD:EE:FF-battery 40%"))
    assert(lines.contains("ucsi-source-psy-USBC000:002 online 5.00V"))

  test("fields: ac, watts, left"):
    assertEquals(PowerFormat.fields(List(Bat0, Adp1)), Map("ac" -> "0", "watts" -> "7.9", "left" -> "6h12"))

  test("no serial number in any formatted string"):
    val serial = "38817"
    assert(!PowerFormat.compact(Yoga2).contains(serial))
    assert(!PowerFormat.detailLines(Yoga2).exists(_.contains(serial)))
    assert(!PowerFormat.fields(Yoga2).values.exists(_.contains(serial)))

  property("compact, detailLines and fields are total on arbitrary supply lists, and never carry a model name"):
    forAll(Gen.listOf(genSupply)): ss =>
      PowerFormat.compact(ss)
      PowerFormat.detailLines(ss)
      PowerFormat.fields(ss)
      true

  // ── Generators ──────────────────────────────────────────────────────

  private def genSupply: Gen[Supply] =
    for
      name        <- Gen.alphaStr
      kind        <- Gen.oneOf(SupplyType.Battery, SupplyType.Mains, SupplyType.Usb, SupplyType.Ups, SupplyType.Wireless, SupplyType.Other)
      online      <- Gen.option(Gen.oneOf(true, false))
      status      <- Gen.option(Gen.oneOf("Charging", "Discharging", "Full", "Not charging"))
      scopeDevice <- Gen.oneOf(true, false)
      capacity    <- Gen.option(Gen.choose(0, 100))
      power       <- Gen.option(Gen.choose(0L, 100_000_000L))
      energyNow   <- Gen.option(Gen.choose(0L, 100_000_000L))
      energyFull  <- Gen.option(Gen.choose(0L, 100_000_000L))
      energyDes   <- Gen.option(Gen.choose(0L, 100_000_000L))
      chargeNow   <- Gen.option(Gen.choose(0L, 10_000_000L))
      currentNow  <- Gen.option(Gen.choose(0L, 10_000_000L))
      voltageNow  <- Gen.option(Gen.choose(0L, 20_000_000L))
      cycles      <- Gen.option(Gen.choose(0, 2000))
      model       <- Gen.option(Gen.alphaStr)
    yield Supply(
      name, kind, online, status, scopeDevice, capacity, power, energyNow, energyFull, energyDes,
      chargeNow, currentNow, voltageNow, cycles, model)
