package core.plugin

/**
 * What strut's shell does with one [[PluginLife.step]] — the
 * actions turned into effects the host executes and the stderr lines it
 * prints (`checks/plugin-test.sh` greps them). Pure, so the wording and the
 * Recycle/Retry ordering are JVM-tested.
 */
enum PluginEffect:
  /** Drop store + instance, new store, instantiate, `init(max)`, `poll-interval-ms` (design §3). */
  case Restart
  /** Call `render()` now (a retry after the back-off). */
  case Render
  /** Replace the slot with the `!<name>` placeholder. */
  case Placeholder
  /** One line, printed as `[plugin <name>] <line>`. */
  case Log(line: String)

object PluginRun:

  def policy(spec: PluginSpec): LifePolicy = LifePolicy(recycleAfter = spec.recycleAfter)

  /**
   * `Recycle` on a `Rendered` from `Running` is the render-count recycle
   * (logged `recycled after <n> renders`); `Recycle` from `Failed` is the
   * retry's fresh instance. A failure logs `failed: <reason>`, the move to
   * `Dead` logs `dead: <reason>` instead.
   */
  def step(spec: PluginSpec, s: PluginState, ev: PluginEvent, nowMs: Long): (PluginState, List[PluginEffect]) =
    val (next, actions) = PluginLife.step(s, ev, nowMs, policy(spec))
    val effects = actions.map {
      case PluginAction.Recycle =>
        (s, ev) match
          case (PluginState.Running(_), PluginEvent.Rendered) =>
            List(PluginEffect.Log(s"recycled after ${spec.recycleAfter} renders"), PluginEffect.Restart)
          case _ => List(PluginEffect.Restart)
      case PluginAction.Retry              => List(PluginEffect.Render)
      case PluginAction.ShowPlaceholder(_) => List(PluginEffect.Placeholder)
      case PluginAction.Log(reason) =>
        next match
          case PluginState.Dead(_) => List(PluginEffect.Log(s"dead: $reason"))
          case _                   => List(PluginEffect.Log(s"failed: $reason"))
    }.flatten
    (next, effects)

  /** The retry deadline a `Failed` plugin is waiting for; `None` otherwise. */
  def retryAt(s: PluginState): Option[Long] = s match
    case PluginState.Failed(_, _, _, at) => Some(at)
    case _                               => None
