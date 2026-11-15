package core.input

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.output.OutputConfig.Json

/**
 * The `pointer` and `touchpad` sections of
 * `/etc/swc/config.json` — `pointer.naturalScroll` for mice,
 * `touchpad.naturalScroll` for touchpads (libinput's tell: the device
 * supports tap-to-click), plus `pointer.accelProfile`, `pointer.accelSpeed`,
 * `pointer.leftHanded`, `touchpad.tapping`, `touchpad.disableWhileTyping`.
 * Defaults for the two `naturalScroll` flags mirror
 * `nix/modules/desktop-config.nix`: mouse off, touchpad on, always applied.
 * The other five fields are `Option`s: absent (or null) means libinput's
 * own device default is left alone, never overridden.
 *
 * Earlier the shell hardcoded natural scrolling ON for every pointer
 * device, and tap-to-click and disable-while-typing were forced
 * on and the acceleration profile forced to `adaptive` whenever a device
 * supported them, and `accelSpeed` / `leftHanded` were read by no swc code.
 */
final case class PointerConfig(
  mouseNaturalScroll: Boolean,
  touchpadNaturalScroll: Boolean,
  accelProfile: Option[String] = None,        // "adaptive" | "flat"
  accelSpeed: Option[Double] = None,          // clamped to [-1.0, 1.0]
  leftHanded: Option[Boolean] = None,
  tapping: Option[Boolean] = None,            // touchpad.tapping
  disableWhileTyping: Option[Boolean] = None) // touchpad.disableWhileTyping

object PointerConfig:

  val default: PointerConfig = PointerConfig(mouseNaturalScroll = false, touchpadNaturalScroll = true)

  val AccelSpeedRange: (Double, Double) = (-1.0, 1.0)

  // Bits of the `supported` mask [[compositor.ffi.Helpers.helper_configure_pointer]]
  // returns, naming which configured setting the device actually accepted.
  val NaturalSupported: Int      = 1 << 0
  val AccelProfileSupported: Int = 1 << 1
  val AccelSpeedSupported: Int   = 1 << 2
  val LeftHandedSupported: Int   = 1 << 3
  val TapSupported: Int          = 1 << 4
  val DwtSupported: Int          = 1 << 5

  /**
   * The pointer settings, plus one warning per dropped or clamped value.
   * Never throws: invalid JSON gives the default and one warning. Missing or
   * null sections and keys are not warnings.
   */
  def parse(json: String): (PointerConfig, List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          val warnings = List.newBuilder[String]

          def section(key: String): Map[String, Json] =
            top.get(key) match
              case None | Some(Json.Null) => Map.empty
              case Some(Json.Obj(fields)) => fields
              case Some(j) =>
                warnings += s"config: $key ${Json.show(j)} is not an object; ignored"
                Map.empty

          def flag(fields: Map[String, Json], key: String, path: String): Option[Boolean] =
            fields.get(key) match
              case None | Some(Json.Null) => None
              case Some(Json.Bool(b))     => Some(b)
              case Some(j) =>
                warnings += s"config: $path ${Json.show(j)} is not true|false; ignored"
                None

          // "pointer" processed in full before "touchpad" (the warning order).
          val pointerSection = section("pointer")
          val mouseNatural   = flag(pointerSection, "naturalScroll", "pointer.naturalScroll")
          val leftHanded     = flag(pointerSection, "leftHanded", "pointer.leftHanded")

          val accelProfile: Option[String] =
            pointerSection.get("accelProfile") match
              case None | Some(Json.Null) => None
              case Some(Json.Str(s)) if s == "adaptive" || s == "flat" => Some(s)
              case Some(j) =>
                warnings += s"config: pointer.accelProfile ${Json.show(j)} is not adaptive|flat; ignored"
                None

          val accelSpeed: Option[Double] =
            pointerSection.get("accelSpeed") match
              case None | Some(Json.Null) => None
              case Some(Json.Num(n)) =>
                val d        = n.toDouble
                val (lo, hi) = AccelSpeedRange
                if d < lo then
                  warnings += s"config: pointer.accelSpeed $d is below $lo; clamped to $lo"
                  Some(lo)
                else if d > hi then
                  warnings += s"config: pointer.accelSpeed $d is above $hi; clamped to $hi"
                  Some(hi)
                else Some(d)
              case Some(j) =>
                warnings += s"config: pointer.accelSpeed ${Json.show(j)} is not a number; ignored"
                None

          val touchpadSection = section("touchpad")
          val touchpadNatural = flag(touchpadSection, "naturalScroll", "touchpad.naturalScroll")
          val tapping         = flag(touchpadSection, "tapping", "touchpad.tapping")
          val dwt             = flag(touchpadSection, "disableWhileTyping", "touchpad.disableWhileTyping")

          (PointerConfig(
            mouseNaturalScroll    = mouseNatural.getOrElse(default.mouseNaturalScroll),
            touchpadNaturalScroll = touchpadNatural.getOrElse(default.touchpadNaturalScroll),
            accelProfile = accelProfile,
            accelSpeed = accelSpeed,
            leftHanded = leftHanded,
            tapping = tapping,
            disableWhileTyping = dwt), warnings.result())
        case _ => (default, List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (default, List(s"config: invalid JSON (${e.getMessage}); ignored"))

  /** What a newly added pointer device gets, by its class. */
  def naturalScrollFor(touchpad: Boolean, c: PointerConfig): Boolean =
    if touchpad then c.touchpadNaturalScroll else c.mouseNaturalScroll

  private def onOff(b: Boolean) = if b then "on" else "off"

  /** The start-up log line. */
  def logLine(c: PointerConfig): String =
    s"[compositor] config: natural scroll mouse ${onOff(c.mouseNaturalScroll)}, touchpad ${onOff(c.touchpadNaturalScroll)} " +
      "(applied as pointer devices appear and on reload-config)"

  /**
   * Logged once per device at add and at `reload-config`
   * (`InputDevices.applyPointerConfig`). `supported` is the bitmask
   * `helper_configure_pointer` returned: a field the config set but the
   * device does not support shows `unsupported`; a field the config left
   * unset shows `default` (libinput's own device default, never queried).
   */
  def deviceLogLine(name: String, touchpad: Boolean, natural: Boolean, c: PointerConfig, supported: Int): String =
    def boolToken(configured: Option[Boolean], bit: Int): String =
      configured match
        case None    => "default"
        case Some(b) => if (supported & bit) != 0 then onOff(b) else "unsupported"
    val naturalTok = if (supported & NaturalSupported) != 0 then onOff(natural) else "unsupported"
    val profileTok = c.accelProfile match
      case None    => "default"
      case Some(p) => if (supported & AccelProfileSupported) != 0 then p else "unsupported"
    val speedTok = c.accelSpeed match
      case None    => "default"
      case Some(s) => if (supported & AccelSpeedSupported) != 0 then s.toString else "unsupported"
    s"[compositor] pointer $name: touchpad=${onOff(touchpad)} natural=$naturalTok accel=$profileTok/$speedTok " +
      s"left_handed=${boolToken(c.leftHanded, LeftHandedSupported)} tap=${boolToken(c.tapping, TapSupported)} " +
      s"dwt=${boolToken(c.disableWhileTyping, DwtSupported)}"
