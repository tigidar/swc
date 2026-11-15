package core.output

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import OutputConfig.Json

/**
 * The screen-cycle keys of `/etc/swc/config.json`
 * (`swc.desktop.startupScreenCycle`, `swc.desktop.screenCycleOffSeconds`).
 * A screen cycle commits every output off, waits `offSeconds`, and commits
 * every one on again — what lights beast's HDMI-A-1 under nouveau.
 */
final case class ScreenCycleConfig(startup: Boolean, offSeconds: Long)

object ScreenCycleConfig:

  /** The operator's short-cycle test may change it. */
  val DefaultOffSeconds = 3L

  val default: ScreenCycleConfig = ScreenCycleConfig(startup = false, offSeconds = DefaultOffSeconds)

  /**
   * The two top-level keys, plus one warning per dropped value. Never throws:
   * invalid JSON gives the default and one warning. Missing keys are not warnings.
   */
  def parse(json: String): (ScreenCycleConfig, List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          val warnings = List.newBuilder[String]
          def field[A](key: String, expected: String)(f: PartialFunction[Json, A]): Option[A] =
            top.get(key) match
              case None | Some(Json.Null) => None
              case Some(j) =>
                val r = f.lift(j)
                if r.isEmpty then warnings += s"config: $key ${Json.show(j)} is not $expected; ignored"
                r
          val startup = field("startupScreenCycle", "true|false") { case Json.Bool(b) => b }
          val off = field("screenCycleOffSeconds", "a non-negative integer") {
            case Json.Num(n) if n.isValidLong && n >= 0 => n.toLong
          }
          (ScreenCycleConfig(startup.getOrElse(default.startup), off.getOrElse(default.offSeconds)), warnings.result())
        case _ => (default, List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (default, List(s"config: invalid JSON (${e.getMessage}); ignored"))

  /** Printed when a cycle turns the outputs off. */
  def logLine(outputs: Int, offMs: Long): String =
    val s = (BigDecimal(offMs) / 1000).bigDecimal.stripTrailingZeros.toPlainString
    s"[compositor] screen cycle: off $outputs outputs, on in $s s"
