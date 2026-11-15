package core.ipc

import munit.FunSuite

import swc.ipc.{Capability, Sockets}

/** The `ipcSockets` key of `/etc/swc/config.json` (ADR compositor-adr-0003 decision 6). */
class IpcSocketsConfigSpec extends FunSuite:

  test("absent key: Sockets.defaults, no warning"):
    assertEquals(IpcSocketsConfig.parse("""{"terminal":"foot"}"""), (Sockets.defaults, Nil))

  test("swc.sock off: only the other two, in defaults order"):
    assertEquals(
      IpcSocketsConfig.parse("""{"ipcSockets":{"swc.sock":"off"}}"""),
      (List("swc-ctl.sock" -> Capability.Control, "swc-ro.sock" -> Capability.Observe), Nil))

  test("swc.sock control: swc.sock at control, others default"):
    assertEquals(
      IpcSocketsConfig.parse("""{"ipcSockets":{"swc.sock":"control"}}"""),
      (List("swc.sock" -> Capability.Control, "swc-ctl.sock" -> Capability.Control, "swc-ro.sock" -> Capability.Observe), Nil))

  test("unknown value: that socket off and one warning"):
    assertEquals(
      IpcSocketsConfig.parse("""{"ipcSockets":{"swc.sock":"root"}}"""),
      (Sockets.defaults.filter(_._1 != "swc.sock"),
        List("config: ipcSockets.swc.sock \"root\" is not privileged|control|observe|off; socket off")))

  test("unknown key: defaults and one warning"):
    assertEquals(
      IpcSocketsConfig.parse("""{"ipcSockets":{"x.sock":"observe"}}"""),
      (Sockets.defaults, List("config: ipcSockets.x.sock is not a known socket; ignored")))

  test("ipcSockets not an object: swc.sock off and one warning"):
    assertEquals(IpcSocketsConfig.parse("""{"ipcSockets":3}"""),
      (Sockets.defaults.filter(_._1 != "swc.sock"), List("config: ipcSockets 3 is not an object; swc.sock off")))

  test("invalid JSON: swc.sock off and one warning"):
    val (grants, warnings) = IpcSocketsConfig.parse("not json")
    assertEquals(grants, Sockets.defaults.filter(_._1 != "swc.sock"))
    assertEquals(warnings.size, 1)
    assert(warnings.head.startsWith("config: invalid JSON"))

  test("top level not an object: swc.sock off and one warning"):
    assertEquals(IpcSocketsConfig.parse("[]"),
      (Sockets.defaults.filter(_._1 != "swc.sock"), List("config: top level is not an object; ignored")))
    assertEquals(IpcSocketsConfig.atStartUp(Some(Right("[]"))),
      (Sockets.defaults.filter(_._1 != "swc.sock"), List("config: top level is not an object; swc.sock off")))

  test("absent ipcSockets entirely, empty object: defaults, no warning"):
    assertEquals(IpcSocketsConfig.parse("{}"), (Sockets.defaults, Nil))

  test("empty ipcSockets object: defaults, no warning"):
    assertEquals(IpcSocketsConfig.parse("""{"ipcSockets":{}}"""), (Sockets.defaults, Nil))

  // ── An unreadable grant is the narrowest grant, not the widest ──

  private val lowerTiers = List("swc-ctl.sock" -> Capability.Control, "swc-ro.sock" -> Capability.Observe)

  test("row 2: swc.sock \"Off\" (wrong case) — swc.sock off, no Privileged grant, the warning names it"):
    assertEquals(
      IpcSocketsConfig.parse("""{"ipcSockets":{"swc.sock":"Off"}}"""),
      (lowerTiers, List("config: ipcSockets.swc.sock \"Off\" is not privileged|control|observe|off; socket off")))

  test("row 3: swc.sock false — swc.sock off, no Privileged grant, the warning names it"):
    assertEquals(
      IpcSocketsConfig.parse("""{"ipcSockets":{"swc.sock":false}}"""),
      (lowerTiers, List("config: ipcSockets.swc.sock false is not privileged|control|observe|off; socket off")))

  test("row 4: ipcSockets \"off\" (not an object) — swc.sock off, the lower tiers natural"):
    assertEquals(
      IpcSocketsConfig.parse("""{"ipcSockets":"off"}"""),
      (lowerTiers, List("config: ipcSockets \"off\" is not an object; swc.sock off")))

  test("row 5: a file that is not JSON (trailing comma) — swc.sock off, the lower tiers natural"):
    val (grants, warnings) = IpcSocketsConfig.atStartUp(Some(Right("""{"ipcSockets":{"swc.sock":"off"},}""")))
    assertEquals(grants, lowerTiers)
    assertEquals(warnings.size, 1)
    assert(warnings.head.startsWith("config: invalid JSON ("), warnings.head)
    assert(warnings.head.endsWith("; swc.sock off"), warnings.head)
    // reload/check-config: the same grants, the text every other reader gives (one error per broken file).
    val (reloadGrants, reloadWarnings) = IpcSocketsConfig.parse("""{"ipcSockets":{"swc.sock":"off"},}""")
    assertEquals(reloadGrants, lowerTiers)
    assertEquals(reloadWarnings, List(warnings.head.stripSuffix("swc.sock off") + "ignored"))

  test("an unknown swc-ctl.sock value — swc-ctl.sock off, the other two natural"):
    assertEquals(
      IpcSocketsConfig.parse("""{"ipcSockets":{"swc-ctl.sock":"Control"}}"""),
      (List("swc.sock" -> Capability.Privileged, "swc-ro.sock" -> Capability.Observe),
        List("config: ipcSockets.swc-ctl.sock \"Control\" is not privileged|control|observe|off; socket off")))

  test("no unreadable value yields a Privileged grant on swc.sock"):
    for json <- List("""{"ipcSockets":{"swc.sock":"root"}}""", """{"ipcSockets":{"swc.sock":null}}""",
        """{"ipcSockets":3}""", """{"ipcSockets":[]}""", "not json", "[]", "3", "")
    do
      val (grants, warnings) = IpcSocketsConfig.atStartUp(Some(Right(json)))
      assert(!grants.exists(_._1 == "swc.sock"), s"$json -> $grants")
      assert(!grants.exists(_._2 == Capability.Privileged), s"$json -> $grants")
      assert(warnings.exists(_.endsWith("off")), s"$json -> $warnings")
      assertEquals(IpcSocketsConfig.parse(json)._1, grants)

  test("start-up: no system file — Sockets.defaults, no warning"):
    assertEquals(IpcSocketsConfig.atStartUp(None), (Sockets.defaults, Nil))

  test("start-up: a system file that exists and cannot be read — swc.sock off"):
    assertEquals(IpcSocketsConfig.atStartUp(Some(Left("cannot open /etc/swc/config.json (errno 13)"))),
      (lowerTiers, List("config: cannot open /etc/swc/config.json (errno 13); swc.sock off")))

  test("start-up: a readable file reads as parse does"):
    for json <- List("{}", """{"ipcSockets":{"swc.sock":"off"}}""", """{"ipcSockets":{"swc.sock":"control"}}""",
        """{"ipcSockets":{"swc.sock":"Off"}}""", """{"ipcSockets":"off"}""")
    do assertEquals(IpcSocketsConfig.atStartUp(Some(Right(json))), IpcSocketsConfig.parse(json))

  test("start-up: a broken system file under a valid overrides file is still swc.sock off"):
    import core.config.ConfigOverrides
    val system = ConfigOverrides.Read("/etc/swc/config.json", Some(Right("""{"ipcSockets":{"swc.sock":"off"},}""")))
    val layered = ConfigOverrides.layer(system, ConfigOverrides.Read("/home/u/.config/swc/overrides.json", Some(Right("""{"gamma":0.9}"""))))
    // The merged tree is the overlay over `{}`: read alone it has no ipcSockets key at all.
    assertEquals(IpcSocketsConfig.parse(layered.json.get), (Sockets.defaults, Nil))
    assertEquals(IpcSocketsConfig.atStartUp(system.text)._1, lowerTiers)
