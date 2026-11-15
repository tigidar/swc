package core.plugin

/**
 * A plugin's failure / recycle / back-off state machine
 * ([[projects.internal.strut.designs.wasm-plugin-host]] §4): `Running` while
 * renders succeed, `Failed` after a trap / deadline / init or decode error
 * (placeholder shown, retried after a back-off), `Dead` once `maxAttempts`
 * retries have been spent inside one `windowMs` window — terminal in this
 * ticket; a plugin reload on `SIGUSR2` is not part of this state
 * machine.
 */
enum PluginState:
  case Running(renders: Int)
  case Failed(reason: String, attempts: Int, firstAtMs: Long, retryAtMs: Long)
  case Dead(reason: String)

enum PluginEvent:
  case Rendered
  case Trapped(msg: String)
  case Deadline
  case InitErr(msg: String)
  case DecodeErr(msg: String)
  case RetryDue

enum PluginAction:
  case Recycle
  case Retry
  case ShowPlaceholder(text: String)
  case Log(line: String)

/**
 * `recycleAfter = 0` disables the render-count recycle; `maxAttempts` is the
 * retry budget inside one continuous failure episode, counted from the
 * episode's first failure (`firstAtMs`) and reset the moment a render
 * succeeds (back to `Running`) or `windowMs` has elapsed since the episode
 * began.
 */
final case class LifePolicy(
  recycleAfter: Int = 3600,
  maxAttempts:  Int = 3,
  windowMs:     Long = 60000,
  backoffMs:    Long = 5000
)

object PluginLife:

  /** `Some(reason)` for the four events that mark a failed render cycle. */
  private def failureReason(ev: PluginEvent): Option[String] = ev match
    case PluginEvent.Trapped(msg)   => Some(msg)
    case PluginEvent.Deadline       => Some("deadline exceeded")
    case PluginEvent.InitErr(msg)   => Some(msg)
    case PluginEvent.DecodeErr(msg) => Some(msg)
    case PluginEvent.Rendered       => None
    case PluginEvent.RetryDue       => None

  /** [[PluginAction.ShowPlaceholder]]'s text is the failure reason; `!<name>` (design §3) is composed by the caller, which knows the plugin's name. */
  private def failActions(reason: String): List[PluginAction] =
    List(PluginAction.ShowPlaceholder(reason), PluginAction.Log(reason))

  def step(s: PluginState, ev: PluginEvent, nowMs: Long, p: LifePolicy): (PluginState, List[PluginAction]) =
    s match
      case PluginState.Dead(_) =>
        (s, Nil)

      case PluginState.Running(renders) =>
        failureReason(ev) match
          case Some(reason) =>
            (PluginState.Failed(reason, 0, nowMs, nowMs + p.backoffMs), failActions(reason))
          case None =>
            ev match
              case PluginEvent.Rendered =>
                val n = renders + 1
                if p.recycleAfter > 0 && n >= p.recycleAfter then
                  (PluginState.Running(0), List(PluginAction.Recycle))
                else
                  (PluginState.Running(n), Nil)
              case PluginEvent.RetryDue =>
                (s, Nil)
              case _ =>
                (s, Nil) // unreachable: failureReason covers the remaining cases

      case f @ PluginState.Failed(reason, attempts, firstAtMs, retryAtMs) =>
        failureReason(ev) match
          case Some(newReason) =>
            // The retry the last RetryDue triggered failed again; the retry
            // schedule (attempts, retryAtMs) is unchanged, only the reason.
            (PluginState.Failed(newReason, attempts, firstAtMs, retryAtMs), failActions(newReason))
          case None =>
            ev match
              case PluginEvent.Rendered =>
                (PluginState.Running(1), Nil)
              case PluginEvent.RetryDue =>
                if nowMs < retryAtMs then (f, Nil)
                else
                  val freshWindow = nowMs - firstAtMs > p.windowMs
                  val (baseAttempts, baseFirstAtMs) = if freshWindow then (0, nowMs) else (attempts, firstAtMs)
                  if baseAttempts >= p.maxAttempts then
                    (PluginState.Dead(reason), failActions(reason))
                  else
                    (PluginState.Failed(reason, baseAttempts + 1, baseFirstAtMs, nowMs + p.backoffMs), List(PluginAction.Recycle, PluginAction.Retry))
              case _ =>
                (f, Nil) // unreachable: failureReason covers the remaining cases
