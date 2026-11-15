package strut.sys

import core.sys.dev.{Asound, Card, InputDev, InputDevs, Pci, PciClass, PcmState, PcmSub, Usb, UsbDev, UsbDiff}

/**
 * USB, PCI, input and ALSA sources through [[SysFile]],
 * each on its own cadence (design §2 S17, S21), same "own cadence, gated
 * internally" shape as [[RadioReader]]:
 *
 *   - `/sys/bus/usb/devices` listed every **2 s**; attribute files are read
 *     only for names that are new since the previous listing, and a
 *     vanished name drops from the cache (Decided: hotplug by directory
 *     diff). Names added by a listing are reported as `added` until the
 *     next listing — the widget's one-poll-period plug-in notice. The
 *     first listing reports nothing as added.
 *   - PCI classes (`/sys/bus/pci/devices/<addr>/class`) at start-up and on
 *     `SIGUSR2` (`force = true`) only.
 *   - `/proc/bus/input/devices` and `/proc/asound/cards` every 10 s.
 *   - `/proc/asound/card<N>/pcm<D>p/sub<S>/status` every **2 s**, over the
 *     card list of the last 10 s read.
 *
 * No `/proc/asound` directory → `audio` is `None` and the shell drops the
 * audio widget.
 */
final class DevReader(tickMs: Int = DevReader.DefaultTickMs):
  import DevReader.*

  private var usbElapsedMs  = 0
  private var slowElapsedMs = 0
  private var pcmElapsedMs  = 0
  private var first         = true

  private var usbCache: Map[String, UsbDev] = Map.empty
  private var added: List[UsbDev]           = Nil
  private var pci: Map[PciClass, Int]       = Map.empty
  private var inputs: List[InputDev]        = Nil
  private var cards: Option[List[Card]]     = None
  private var pcms: List[PcmSub]            = Nil

  def poll(force: Boolean = false): Snapshot =
    if first || force then pci = readPci()

    if first || force || usbElapsedMs >= UsbMs then
      usbElapsedMs = 0
      relistUsb()
    else usbElapsedMs += tickMs

    if first || force || slowElapsedMs >= SlowMs then
      slowElapsedMs = 0
      inputs = SysFile.read(InputDevices).map(InputDevs.parse).getOrElse(Nil)
      cards  = readCards()
    else slowElapsedMs += tickMs

    if first || force || pcmElapsedMs >= PcmMs then
      pcmElapsedMs = 0
      pcms = readPcms()
    else pcmElapsedMs += tickMs

    first = false
    Snapshot(usbCache.values.toList.sortBy(_.bus), added, pci, inputs, cards.map(Audio(_, pcms)))

  private def relistUsb(): Unit =
    val names            = SysFile.list(UsbDir).filter(Usb.isDevice).toSet
    val (fresh, removed) = UsbDiff.between(usbCache.keySet, names)
    val read             = fresh.toList.sorted.map(n => n -> readUsb(n))
    added = if first then Nil else read.map(_._2)
    usbCache = usbCache -- removed ++ read

  private def readUsb(name: String): UsbDev =
    def attr(a: String) = SysFile.read(s"$UsbDir/$name/$a").map(_.trim)
    UsbDev(
      name,
      attr("idVendor").getOrElse("0000"),
      attr("idProduct").getOrElse("0000"),
      attr("bDeviceClass").getOrElse(""),
      attr("product"),
      attr("manufacturer")
    )

  private def readPci(): Map[PciClass, Int] =
    Pci.counts(SysFile.list(PciDir).flatMap(a => SysFile.read(s"$PciDir/$a/class").flatMap(Pci.classOf)))

  private def readCards(): Option[List[Card]] =
    if SysFile.list(AsoundDir).isEmpty then None
    else Some(SysFile.read(s"$AsoundDir/cards").map(Asound.cards).getOrElse(Nil))

  private def readPcms(): List[PcmSub] =
    cards.getOrElse(Nil).flatMap { c =>
      val card = s"card${c.index}"
      SysFile.list(s"$AsoundDir/$card").filter(_.matches("""pcm\d+p""")).sorted.flatMap { pcm =>
        SysFile.list(s"$AsoundDir/$card/$pcm").filter(_.matches("""sub\d+""")).sorted.map { sub =>
          val path = s"$card/$pcm/$sub"
          PcmSub(path, SysFile.read(s"$AsoundDir/$path/status").map(Asound.pcmState).getOrElse(PcmState.Unknown))
        }
      }
    }

object DevReader:
  private val DefaultTickMs = 2000
  private val UsbMs         = 2000
  private val SlowMs        = 10000
  private val PcmMs         = 2000
  private val UsbDir        = "/sys/bus/usb/devices"
  private val PciDir        = "/sys/bus/pci/devices"
  private val InputDevices  = "/proc/bus/input/devices"
  private val AsoundDir     = "/proc/asound"

  /** The cards and their playback substreams; absent when `/proc/asound` is. */
  final case class Audio(cards: List[Card], pcms: List[PcmSub])

  /** One poll's view: USB devices and this period's additions, PCI counts, input devices, audio. */
  final case class Snapshot(
    usb: List[UsbDev],
    added: List[UsbDev],
    pci: Map[PciClass, Int],
    inputs: List[InputDev],
    audio: Option[Audio]
  )
