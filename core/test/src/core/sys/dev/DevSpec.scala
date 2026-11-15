package core.sys.dev

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class DevSpec extends ScalaCheckSuite:

  // ── Fixtures ────────────────────────────────────────────────────────
  // Host note (same precedent as the other `core.sys` specs): the
  // loop host is a desktop, not the laptop — these fixtures are synthetic,
  // laptop-shaped (Lenovo Yoga Slim 7, SOF audio, ELAN touchpad), as of
  // 2026-10-20. The AT keyboard's KEY bitmap is a desktop capture of the
  // same i8042 keyboard; the RUNNING status is synthetic (AC (a)).

  private val Yoga2UsbDirs: List[String] =
    List("usb1", "usb2", "usb3", "1-0:1.0", "3-0:1.0", "3-9", "3-9:1.0", "3-9:1.1", "3-10", "3-10:1.0", "3-10.2", "3-10.2:1.0")

  private val Yoga2InputDevices: String =
    """I: Bus=0019 Vendor=0000 Product=0001 Version=0000
      |N: Name="Power Button"
      |P: Phys=LNXPWRBN/button/input0
      |S: Sysfs=/devices/LNXSYSTM:00/LNXPWRBN:00/input/input0
      |U: Uniq=
      |H: Handlers=kbd event0
      |B: PROP=0
      |B: EV=3
      |B: KEY=10000000000000 0
      |
      |I: Bus=0019 Vendor=0000 Product=0003 Version=0000
      |N: Name="Sleep Button"
      |H: Handlers=kbd event1
      |B: PROP=0
      |B: EV=3
      |B: KEY=4000 0 0
      |
      |I: Bus=0019 Vendor=0000 Product=0005 Version=0000
      |N: Name="Lid Switch"
      |H: Handlers=event2
      |B: PROP=0
      |B: EV=21
      |B: SW=1
      |
      |I: Bus=0011 Vendor=0001 Product=0001 Version=ab83
      |N: Name="AT Translated Set 2 keyboard"
      |P: Phys=isa0060/serio0/input0
      |H: Handlers=sysrq kbd leds event3
      |B: PROP=0
      |B: EV=120013
      |B: KEY=20000000001f0000 0 40000 0 0 0 0 402000007 f780307af830d001 feffffdfffcfffff fffffffffffffffe
      |B: MSC=10
      |B: LED=7
      |
      |I: Bus=0019 Vendor=0000 Product=0006 Version=0000
      |N: Name="Video Bus"
      |H: Handlers=kbd event4
      |B: PROP=0
      |B: EV=3
      |B: KEY=3e000b00000000 0 0 0
      |
      |I: Bus=0018 Vendor=04f3 Product=31be Version=0100
      |N: Name="ELAN06FA:00 04F3:31BE Touchpad"
      |H: Handlers=mouse0 event5
      |B: PROP=5
      |B: EV=1b
      |B: KEY=e520 10000 0 0 0 0
      |B: ABS=2e0800000000003
      |
      |I: Bus=0003 Vendor=046d Product=c52b Version=0111
      |N: Name="Logitech USB Receiver Mouse"
      |H: Handlers=mouse1 event6
      |B: PROP=0
      |B: EV=17
      |B: KEY=ffff0000 0 0 0 0
      |B: REL=1943
      |
      |I: Bus=0000 Vendor=0000 Product=0000 Version=0000
      |N: Name="sof-hda-dsp Headphone"
      |H: Handlers=event7
      |B: PROP=0
      |B: EV=21
      |B: SW=4
      |
      |I: Bus=0000 Vendor=0000 Product=0000 Version=0000
      |N: Name="sof-hda-dsp HDMI/DP,pcm=3"
      |H: Handlers=event8
      |B: PROP=0
      |B: EV=21
      |B: SW=140
      |""".stripMargin

  private val Yoga2Cards: String =
    """ 0 [sofhdadsp      ]: sof-hda-dsp - sof-hda-dsp
      |                      LENOVO-82A3-YogaSlim7-14ITL05-LNVNB161216
      |""".stripMargin

  private val Yoga2ClosedStatus = "closed\n"

  private val RunningStatus: String =
    """state: RUNNING
      |owner_pid   : 1234
      |trigger_time: 1234.567
      |tstamp      : 1234.600
      |delay       : 1024
      |avail       : 2048
      |avail_max   : 2112
      |-----
      |hw_ptr      : 96000
      |appl_ptr    : 97024
      |""".stripMargin

  private def dev(bus: String, cls: String = "00", name: Option[String] = None, manufacturer: Option[String] = None) =
    UsbDev(bus, "04e8", "6860", cls, name, manufacturer)

  // ── Usb ─────────────────────────────────────────────────────────────

  test("isDevice: 3-9 and 3-10.2 yes; interfaces and root hubs no"):
    assert(Usb.isDevice("3-9"))
    assert(Usb.isDevice("3-10"))
    assert(Usb.isDevice("3-10.2"))
    assert(!Usb.isDevice("3-9:1.0"))
    assert(!Usb.isDevice("1-0:1.0"))
    assert(!Usb.isDevice("usb3"))
    assert(!Usb.isDevice(""))

  test("isDevice over the laptop listing keeps the three devices"):
    assertEquals(Yoga2UsbDirs.filter(Usb.isDevice), List("3-9", "3-10", "3-10.2"))

  property("isDevice is false for every name containing ':'"):
    forAll(Gen.asciiPrintableStr, Gen.asciiPrintableStr): (a, b) =>
      !Usb.isDevice(s"$a:$b")

  test("display: product text, else manufacturer, else vvvv:pppp"):
    assertEquals(Usb.display(dev("3-9", name = Some("SAMSUNG_Android"), manufacturer = Some("SAMSUNG"))), "SAMSUNG_Android")
    assertEquals(Usb.display(dev("3-9", manufacturer = Some("SAMSUNG"))), "SAMSUNG")
    assertEquals(Usb.display(dev("3-9", name = Some("  "))), "04e8:6860")
    assertEquals(Usb.display(dev("3-9")), "04e8:6860")

  test("UsbDiff.between: added and removed names"):
    assertEquals(UsbDiff.between(Set("3-9", "3-10"), Set("3-10", "3-10.2")), (Set("3-10.2"), Set("3-9")))

  property("UsbDiff.between(s, s) is empty"):
    forAll(Gen.listOf(Gen.alphaNumStr)): xs =>
      UsbDiff.between(xs.toSet, xs.toSet) == (Set.empty[String], Set.empty[String])

  // ── Pci ─────────────────────────────────────────────────────────────

  test("classOf: the base class byte names the class"):
    assertEquals(Pci.classOf("0x030000\n"), Some(PciClass.Display))
    assertEquals(Pci.classOf("0x028000"), Some(PciClass.Network))
    assertEquals(Pci.classOf("0x010802"), Some(PciClass.Storage))
    assertEquals(Pci.classOf("0x040380"), Some(PciClass.Multimedia))
    assertEquals(Pci.classOf("0x0c0330"), Some(PciClass.SerialBus))
    assertEquals(Pci.classOf("0x060400"), Some(PciClass.Bridge))
    assertEquals(Pci.classOf("0x118000"), Some(PciClass.Other))
    assertEquals(Pci.classOf("oops"), None)
    assertEquals(Pci.classOf(""), None)

  test("counts: one entry per class seen"):
    val cs = List("0x030000", "0x028000", "0x060400", "0x060400", "0x0c0330").flatMap(Pci.classOf)
    assertEquals(Pci.counts(cs), Map(PciClass.Display -> 1, PciClass.Network -> 1, PciClass.Bridge -> 2, PciClass.SerialBus -> 1))

  property("classOf is total"):
    forAll(Gen.asciiPrintableStr): s =>
      Pci.classOf(s)
      true

  // ── InputDevs ───────────────────────────────────────────────────────

  test("parse: the laptop fixture's nine records"):
    val ds = InputDevs.parse(Yoga2InputDevices)
    assertEquals(ds.size, 9)
    val kb = ds.find(_.name == "AT Translated Set 2 keyboard").get
    assertEquals(kb.handlers, List("sysrq", "kbd", "leds", "event3"))
    assertEquals(kb.ev, BigInt("120013", 16))

  test("classify: keyboard, pointers, switch, jacks, buttons"):
    val byName = InputDevs.parse(Yoga2InputDevices).map(d => d.name -> InputDevs.classify(d)).toMap
    assertEquals(byName("AT Translated Set 2 keyboard"), InputClass.Keyboard)
    assertEquals(byName("ELAN06FA:00 04F3:31BE Touchpad"), InputClass.Pointer)
    assertEquals(byName("Logitech USB Receiver Mouse"), InputClass.Pointer)
    assertEquals(byName("Lid Switch"), InputClass.Switch)
    assertEquals(byName("sof-hda-dsp Headphone"), InputClass.Jack)
    assertEquals(byName("sof-hda-dsp HDMI/DP,pcm=3"), InputClass.Jack)
    assertEquals(byName("Power Button"), InputClass.Button)
    assertEquals(byName("Sleep Button"), InputClass.Button)
    assertEquals(byName("Video Bus"), InputClass.Button)

  test("peripherals: buttons, lid, video bus and jacks drop out"):
    assertEquals(
      InputDevs.peripherals(InputDevs.parse(Yoga2InputDevices)).map(_.name),
      List("AT Translated Set 2 keyboard", "ELAN06FA:00 04F3:31BE Touchpad", "Logitech USB Receiver Mouse")
    )

  test("peripherals: by class, not by name — a renamed keyboard stays, a 'keyboard' button goes"):
    val ds = InputDevs.parse(Yoga2InputDevices)
    val renamed = ds.map {
      case d if d.name == "AT Translated Set 2 keyboard" => d.copy(name = "Power Button")
      case d if d.name == "Video Bus"                    => d.copy(name = "Keyboard")
      case d                                             => d
    }
    assertEquals(InputDevs.peripherals(renamed).map(_.name).count(_ == "Power Button"), 1)
    assert(!InputDevs.peripherals(renamed).exists(_.name == "Keyboard"))

  test("bitmap: words most significant first; a non-hex word -> 0"):
    assertEquals(InputDevs.bitmap("1 0"), BigInt(1) << 64)
    assertEquals(InputDevs.bitmap("ff"), BigInt(255))
    assertEquals(InputDevs.bitmap("zz 1"), BigInt(0))
    assertEquals(InputDevs.bitmap(""), BigInt(0))

  property("InputDevs.parse and classify are total"):
    forAll(Gen.listOf(Gen.oneOf(Gen.asciiPrintableStr, Gen.const(""), Gen.const("N: Name=\"x\""), Gen.const("B: KEY=zz ff")))): ls =>
      InputDevs.parse(ls.mkString("\n")).map(InputDevs.classify)
      true

  // ── Asound ──────────────────────────────────────────────────────────

  test("cards: the laptop two-line record"):
    assertEquals(
      Asound.cards(Yoga2Cards),
      List(Card(0, "sofhdadsp", "sof-hda-dsp", "LENOVO-82A3-YogaSlim7-14ITL05-LNVNB161216"))
    )

  test("cards: two cards (desktop capture shape)"):
    val text =
      """ 0 [NVidia         ]: HDA-Intel - HDA NVidia
        |                      HDA NVidia at 0xa7000000 irq 17
        | 1 [sofhdadsp      ]: sof-hda-dsp - sof-hda-dsp
        |                      Alienware-Alienwarem16R1-0NW46M
        |""".stripMargin
    assertEquals(Asound.cards(text).map(c => (c.index, c.id, c.driver)), List((0, "NVidia", "HDA-Intel"), (1, "sofhdadsp", "sof-hda-dsp")))

  test("cards: missing /proc/asound text -> Nil"):
    assertEquals(Asound.cards(""), Nil)
    assertEquals(Asound.cards("--- no soundcards ---\n"), Nil)

  test("pcmState: closed, RUNNING, other state words, garbage"):
    assertEquals(Asound.pcmState(Yoga2ClosedStatus), PcmState.Closed)
    assertEquals(Asound.pcmState(RunningStatus), PcmState.Running)
    assertEquals(Asound.pcmState("state: PREPARED\nowner_pid : 1\n"), PcmState.Open("PREPARED"))
    assertEquals(Asound.pcmState("state: SUSPENDED\n"), PcmState.Open("SUSPENDED"))
    assertEquals(Asound.pcmState(""), PcmState.Unknown)
    assertEquals(Asound.pcmState("oops"), PcmState.Unknown)

  property("Asound.cards and pcmState are total"):
    forAll(Gen.asciiPrintableStr): s =>
      Asound.cards(s)
      Asound.pcmState(s)
      true

  // ── DevFormat ───────────────────────────────────────────────────────

  private val Phone = dev("3-10.2", name = Some("SAMSUNG_Android"))
  private val Hub   = dev("3-10", cls = "09", name = Some("USB2.0 Hub"))
  private val Mouse = UsbDev("3-9", "046d", "c52b", "00", Some("USB Receiver"), Some("Logitech"))

  test("usbCompact: count, add notice, empty"):
    assertEquals(DevFormat.usbCompact(List(Mouse, Phone), Nil), "usb 2")
    assertEquals(DevFormat.usbCompact(List(Mouse, Phone), List(Phone)), "+ SAMSUNG_Android")
    assertEquals(DevFormat.usbCompact(Nil, Nil), "")

  test("usbCompact: hubs are not counted"):
    assertEquals(DevFormat.usbCompact(List(Hub), Nil), "")
    assertEquals(DevFormat.usbCompact(List(Hub, Mouse), List(Hub)), "usb 1")

  test("audioCompact: audio while any substream runs"):
    val closed  = PcmSub("card0/pcm0p/sub0", Asound.pcmState(Yoga2ClosedStatus))
    val running = PcmSub("card0/pcm3p/sub0", Asound.pcmState(RunningStatus))
    assertEquals(DevFormat.audioCompact(List(closed)), "")
    assertEquals(DevFormat.audioCompact(List(closed, running)), "audio")
    assertEquals(DevFormat.audioCompact(Nil), "")

  test("usbDetailLines: devices, pci summary, input counts"):
    val pci = Pci.counts(List("0x030000", "0x028000", "0x060400", "0x0c0330").flatMap(Pci.classOf))
    assertEquals(
      DevFormat.usbDetailLines(List(Phone, Hub, Mouse), pci, InputDevs.parse(Yoga2InputDevices)),
      List(
        "usb 3-10.2 SAMSUNG_Android 04e8:6860",
        "usb 3-9 USB Receiver 046d:c52b",
        "pci 4 (display 1, network 1, serial 1, bridge 1)",
        "keyboards 1, pointers 2"
      )
    )

  test("audioDetailLines: card 0 is the first card; substreams with state"):
    val states = List(
      PcmSub("card0/pcm3p/sub0", PcmState.Running),
      PcmSub("card0/pcm0p/sub0", PcmState.Closed)
    )
    assertEquals(
      DevFormat.audioDetailLines(Asound.cards(Yoga2Cards), states),
      List("card 0 sofhdadsp (first card)", "card0/pcm0p/sub0 closed", "card0/pcm3p/sub0 running")
    )

  test("fields: usb count and playing"):
    assertEquals(DevFormat.fields(List(Phone, Hub), List(PcmSub("card0/pcm0p/sub0", PcmState.Running))), Map("usb" -> "1", "playing" -> "1"))
    assertEquals(DevFormat.fields(Nil, Nil), Map("usb" -> "0", "playing" -> "0"))

  property("DevFormat is total on arbitrary inputs"):
    forAll(Gen.listOf(genDev), Gen.listOf(genDev), Gen.listOf(genSub)): (ds, added, subs) =>
      DevFormat.usbCompact(ds, added)
      DevFormat.audioCompact(subs)
      DevFormat.usbDetailLines(ds, Map.empty, Nil)
      DevFormat.audioDetailLines(Nil, subs)
      DevFormat.fields(ds, subs)
      true

  // ── Generators ──────────────────────────────────────────────────────

  private def genDev: Gen[UsbDev] =
    for
      bus  <- Gen.oneOf("3-9", "3-10", "3-10.2", "1-7")
      cls  <- Gen.oneOf("00", "09", "e0", "")
      name <- Gen.option(Gen.asciiPrintableStr)
      man  <- Gen.option(Gen.asciiPrintableStr)
    yield UsbDev(bus, "04e8", "6860", cls, name, man)

  private def genSub: Gen[PcmSub] =
    for
      path  <- Gen.oneOf("card0/pcm0p/sub0", "card1/pcm3p/sub0")
      state <- Gen.oneOf(PcmState.Closed, PcmState.Running, PcmState.Unknown, PcmState.Open("PREPARED"))
    yield PcmSub(path, state)
