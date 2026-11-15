package core.sys.dev

/**
 * The `usb` and `audio` widgets' compact and detail
 * text, and the `fields` map for the config format strings. Pure
 * and total.
 *
 * Choice (the AC's "connected USB peripherals"): hubs (`bDeviceClass` 09)
 * are infrastructure and are neither counted nor listed; every other
 * device is.
 */
object DevFormat:

  private def peripherals(devs: List[UsbDev]): List[UsbDev] =
    devs.filterNot(Usb.isHub).sortBy(_.bus)

  /**
   * `+ <display>` (the first added peripheral, `+N` more appended) for the
   * one poll period `added` is non-empty; else `usb <count>`; empty when no
   * peripheral is connected.
   */
  def usbCompact(devs: List[UsbDev], added: List[UsbDev]): String =
    val plugged = peripherals(added)
    val present = peripherals(devs)
    plugged match
      case first :: rest => s"+ ${Usb.display(first)}" + (if rest.isEmpty then "" else s" +${rest.size}")
      case Nil           => if present.isEmpty then "" else s"usb ${present.size}"

  /** `audio` while any playback substream is `Running`, else empty. */
  def audioCompact(states: List[PcmSub]): String =
    if playing(states) then "audio" else ""

  def playing(states: List[PcmSub]): Boolean = states.exists(_.state == PcmState.Running)

  private val PciOrder = List(
    PciClass.Display    -> "display",
    PciClass.Network    -> "network",
    PciClass.Storage    -> "storage",
    PciClass.Multimedia -> "multimedia",
    PciClass.SerialBus  -> "serial",
    PciClass.Bridge     -> "bridge",
    PciClass.Other      -> "other"
  )

  /**
   * One line per USB peripheral (`usb 3-9 SAMSUNG_Android 04e8:6860`), then
   * `pci <total> (display 1, network 1, …)` (zero classes omitted; absent
   * when no PCI device was read), then `keyboards N, pointers N`.
   */
  def usbDetailLines(devs: List[UsbDev], pci: Map[PciClass, Int], inputs: List[InputDev]): List[String] =
    val usbLines = peripherals(devs).map(d => s"usb ${d.bus} ${Usb.display(d)} ${d.vendor.trim}:${d.product.trim}")
    val total    = pci.values.sum
    val pciLine =
      if total <= 0 then Nil
      else
        val parts = PciOrder.flatMap((c, label) => pci.get(c).filter(_ > 0).map(n => s"$label $n"))
        List(s"pci $total (${parts.mkString(", ")})")
    val classes   = inputs.map(InputDevs.classify)
    val keyboards = classes.count(_ == InputClass.Keyboard)
    val pointers  = classes.count(_ == InputClass.Pointer)
    usbLines ++ pciLine ++ List(s"keyboards $keyboards, pointers $pointers")

  /**
   * `card <index> <id>` per card, card 0 suffixed ` (first card)` (Decided:
   * the kernel has no default device), then `<path> <state>` per playback
   * substream.
   */
  def audioDetailLines(cards: List[Card], states: List[PcmSub]): List[String] =
    val cardLines = cards.sortBy(_.index).map { c =>
      s"card ${c.index} ${c.id}" + (if c.index == 0 then " (first card)" else "")
    }
    val pcmLines = states.sortBy(_.path).map(s => s"${s.path} ${stateWord(s.state)}")
    cardLines ++ pcmLines

  private def stateWord(s: PcmState): String = s match
    case PcmState.Closed  => "closed"
    case PcmState.Running => "running"
    case PcmState.Open(w) => w.toLowerCase
    case PcmState.Unknown => "unknown"

  /** The format-string keys: `usb` (peripheral count), `playing` (`"1"`/`"0"`). */
  def fields(devs: List[UsbDev], states: List[PcmSub]): Map[String, String] =
    Map("usb" -> peripherals(devs).size.toString, "playing" -> (if playing(states) then "1" else "0"))
