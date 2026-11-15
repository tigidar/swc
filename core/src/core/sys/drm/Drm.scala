package core.sys.drm

/**
 * One `/sys/class/drm/<card>-<name>` connector snapshot (design §2 S15).
 * `status` other than exactly `connected` (including `disconnected`,
 * `unknown`, and an unreadable file) -> `connected = false`. `monitor` is
 * supplied by the caller: EDID decode is [[Edid.monitorName]], gated by the
 * reader's "only when connected and only when status changed" cache.
 */
final case class Connector(
  card:          String,
  name:          String,
  connected:     Boolean,
  enabled:       Boolean,
  dpmsOn:        Option[Boolean],
  preferredMode: Option[String],
  monitor:       Option[String]
)

/**
 * Pure parser for `/sys/class/drm` connector directory names and attribute
 * bodies (`drivers/gpu/drm/drm_sysfs.c`, de facto stable; design §2 S15).
 * R1: an unreadable or unexpected body never throws, only degrades the
 * corresponding field.
 */
object Drm:

  private val ConnectorRe = """^(card\d+)-(.+)$""".r

  /**
   * `card1-eDP-1` -> `("card1", "eDP-1")`. A bare card directory (`card1`),
   * `renderD128` or `version` has no `-` after the card number and is
   * `None` — never assume `card0` (the laptop's only card is `card1`).
   */
  def connectorName(dir: String): Option[(String, String)] = dir match
    case ConnectorRe(card, name) => Some((card, name))
    case _                       => None

  /** Assemble one connector from its attribute files' raw bodies. */
  def connector(
    card:    String,
    name:    String,
    status:  Option[String],
    enabled: Option[String],
    dpms:    Option[String],
    modes:   Option[String],
    monitor: Option[String]
  ): Connector =
    val connected     = status.map(_.trim).contains("connected")
    val en            = enabled.map(_.trim).contains("enabled")
    val dpmsOn        = dpms.map(_.trim).map(_ == "On")
    val preferredMode = modes.flatMap(_.linesIterator.nextOption()).map(_.trim).filter(_.nonEmpty)
    Connector(card, name, connected, en, dpmsOn, preferredMode, monitor)
