package core.panel

/** Wired, wireless, or neither (`lo`, `wg0`, …). */
enum IfaceKind:
  case Wired, Wireless, Other

/** One address bound to an interface, kept as its textual form. */
enum Addr:
  case V4(text: String)
  case V6(text: String)

/** Signal strength in dBm. */
opaque type Dbm = Int

object Dbm:
  def apply(n: Int): Dbm = n

  extension (d: Dbm) def value: Int = d

/** The network widget's one piece of pure state. */
final case class NetReading(
  iface:  String,
  kind:   IfaceKind,
  up:     Boolean,
  addrs:  List[Addr],
  ssid:   Option[String],
  signal: Option[Dbm]
)
