package core.sys.radio

/**
 * Which Bluetooth and Wi-Fi adapters exist
 * (`/sys/class/bluetooth`'s `hci` directories, `/sys/class/net` entries
 * with a `wireless` subdirectory) -- presence only, no connection state
 * (BlueZ D-Bus is out of scope, design §3).
 */
final case class Adapters(bluetooth: List[String], wifi: List[String])

/**
 * The `radio` widget's compact and detail text, and the
 * `fields` map for the config format strings. Pure and total.
 *
 * Choice (the AC's "every *present* type of `Wlan`/`Bluetooth`" names no
 * source for "present"; implementer's call, loop operator rule): presence
 * is the **adapter's**, from [[Adapters]] (S19), not merely "this type has
 * an rfkill entry" -- a platform rfkill switch can report a type
 * (`ideapad_wlan`) with no matching hardware left, and [[Adapters]] is the
 * one source that actually knows whether the hardware is still there.
 */
object RadioFormat:

  private def typeName(t: RadioType): String = t match
    case RadioType.Wlan      => "wlan"
    case RadioType.Bluetooth => "bluetooth"
    case RadioType.Wwan      => "wwan"
    case RadioType.Nfc       => "nfc"
    case RadioType.Uwb       => "uwb"
    case RadioType.Gps       => "gps"
    case RadioType.Fm        => "fm"
    case RadioType.Other     => "other"

  private def status(k: Kill): String =
    if k.hard then "hard-blocked" else if k.soft then "soft-blocked" else "unblocked"

  private def wlanBlocked(ks: List[Kill], adapters: Adapters): Boolean =
    adapters.wifi.nonEmpty && Rfkill.blocked(ks, RadioType.Wlan).getOrElse(false)

  private def btBlocked(ks: List[Kill], adapters: Adapters): Boolean =
    adapters.bluetooth.nonEmpty && Rfkill.blocked(ks, RadioType.Bluetooth).getOrElse(false)

  private def wlanHard(ks: List[Kill], adapters: Adapters): Boolean =
    adapters.wifi.nonEmpty && Rfkill.hardBlocked(ks, RadioType.Wlan).getOrElse(false)

  private def btHard(ks: List[Kill], adapters: Adapters): Boolean =
    adapters.bluetooth.nonEmpty && Rfkill.hardBlocked(ks, RadioType.Bluetooth).getOrElse(false)

  /**
   * `airplane` when every *present* type (an adapter of it actually
   * exists) of `Wlan`/`Bluetooth` is blocked; `wifi off` / `bt off` for
   * the single blocked one when not every present type is; empty (zero
   * width) when neither is blocked. A hard block anywhere in the result
   * appends ` (switch)`.
   */
  def compact(ks: List[Kill], adapters: Adapters): String =
    val wlanPresent = adapters.wifi.nonEmpty
    val btPresent   = adapters.bluetooth.nonEmpty
    val wb          = wlanBlocked(ks, adapters)
    val bb          = btBlocked(ks, adapters)

    if !wb && !bb then ""
    else if (!wlanPresent || wb) && (!btPresent || bb) then
      "airplane" + (if wlanHard(ks, adapters) || btHard(ks, adapters) then " (switch)" else "")
    else if wb then "wifi off" + (if wlanHard(ks, adapters) then " (switch)" else "")
    else "bt off" + (if btHard(ks, adapters) then " (switch)" else "")

  /**
   * One line per rfkill entry (`<type> <name> <soft/hard-blocked|unblocked>`),
   * index order, then presence lines from [[Adapters]] (`bluetooth adapter
   * hci0`, `wifi adapter wlp0s20f3`).
   */
  def detailLines(ks: List[Kill], adapters: Adapters): List[String] =
    val killLines = ks.sortBy(_.index).map(k => s"${typeName(k.kind)} ${k.name} ${status(k)}")
    val btLines   = adapters.bluetooth.map(n => s"bluetooth adapter $n")
    val wifiLines = adapters.wifi.map(n => s"wifi adapter $n")
    killLines ++ btLines ++ wifiLines

  /** The format-string keys: `airplane`, `wifi`, `bt` -- `"1"`/`"0"`. */
  def fields(ks: List[Kill], adapters: Adapters): Map[String, String] =
    val wb = wlanBlocked(ks, adapters)
    val bb = btBlocked(ks, adapters)
    Map(
      "airplane" -> (if compact(ks, adapters).startsWith("airplane") then "1" else "0"),
      "wifi"     -> (if wb then "1" else "0"),
      "bt"       -> (if bb then "1" else "0")
    )
