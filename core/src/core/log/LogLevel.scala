package core.log

/**
 * wlroots log verbosity, parsed from `WLR_LOG`.
 *
 * `wlr` is the ordinal of `enum wlr_log_importance` (`wlr/util/log.h`), passed
 * straight to `wlr_log_init`.
 */
enum LogLevel(val wlr: Int):
  case Silent extends LogLevel(0)
  case Error  extends LogLevel(1)
  case Info   extends LogLevel(2)
  case Debug  extends LogLevel(3)

object LogLevel:
  /** Case-insensitive; unknown or empty = `Error`, wlroots' built-in default. */
  def parse(s: String): LogLevel = s.trim.toLowerCase match
    case "silent" => Silent
    case "error"  => Error
    case "info"   => Info
    case "debug"  => Debug
    case _        => Error

  def fromEnv(value: Option[String]): LogLevel = value.fold(Error)(parse)
