package strut.plugin

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio

import core.geometry.Size
import core.panel.PluginView
import core.plugin.{FrameDecoder, PluginCli, PluginEffect, PluginEvent, PluginRun, PluginSpec, PluginState, Preopen, PreopenPolicy, ProcFile, TickSchedule, WitVal}
import strut.sys.SysFile

/**
 * Every configured plugin as a panel slot, driven from strut's
 * poll loop (design §3). Owns the [[PluginHost]] and one [[Guest]] per
 * loadable plugin; feeds each call's outcome to `core.plugin.PluginRun`
 * (`PluginLife` plus the log wording) and executes its effects.
 * A trap, a deadline or a bad frame costs that plugin's slot, never the bar.
 */
final class PluginRuntime private (host: Option[PluginHost], specs: List[PluginSpec], max: Size, logPlugins: Boolean, procfsAllow: Set[ProcFile]):

  private final class Entry(val spec: PluginSpec, var state: PluginState, val guest: Option[Guest], var view: PluginView):
    var intervalMs: Long = 0
    var renders: Long    = 0
    var changed: Boolean = false

  private var schedule = TickSchedule.Empty

  private def log(name: String, line: String): Unit =
    Zone(stdio.fprintf(stdio.stderr, c"[plugin %s] %s\n", toCString(name), toCString(line)))

  private val entries: Vector[Entry] = specs.toVector.map { spec =>
    def dead(reason: String): Entry =
      log(spec.name, s"dead: $reason")
      Entry(spec, PluginState.Dead(reason), None, PluginView.placeholder(spec.name, spec.align))
    host match
      case None    => dead("no wasm engine")
      case Some(h) => PluginRuntime.readFile(spec.path) match
        case Left(why)    => dead(why)
        case Right(bytes) => h.compile(bytes) match
          case Left(why)       => dead(why)
          case Right(component) =>
            // The tier and grant gate, before any guest code runs.
            val imports = ComponentImports.of(h.engine, component).imports
            PluginRuntime.admit(spec, imports) match
              case Left(why) => dead(why)
              case Right((granted, warnings)) =>
                warnings.foreach(w => log(spec.name, w))
                if granted.tier != core.plugin.PluginTier.Pure then
                  granted.preopen.foreach(p => log(spec.name, PreopenPolicy.grantLine(p)))
                Entry(granted, PluginState.Running(0), Some(new Guest(h, granted, component, max, procfsAllow)), PluginView(granted.name, Size(0, 0), Vector.empty, granted.align))
  }

  /** Start every loadable plugin and render it once, so its slot fills before the first tick. */
  def start(nowMs: Long): Unit =
    entries.foreach { e =>
      if !e.state.isInstanceOf[PluginState.Dead] && restart(e, nowMs) then render(e, nowMs)
    }

  def views: Vector[PluginView] = entries.map(_.view)

  /** Plugins whose view changed since the last call (and the flag cleared). */
  def takeChanged(): Vector[String] =
    val names = entries.filter(_.changed).map(_.spec.name)
    entries.foreach(_.changed = false)
    names

  /** The `strut_poll` timeout the plugins need: the next tick or retry, `-1` for none. */
  def timeoutMs(nowMs: Long): Int =
    val retries = entries.flatMap(e => PluginRun.retryAt(e.state)).map(at => math.max(0L, at - nowMs))
    val tick = schedule.timeoutMs(nowMs)
    val all = (if tick >= 0 then Vector(tick.toLong) else Vector.empty) ++ retries
    if all.isEmpty then -1 else math.min(Int.MaxValue.toLong, all.min).toInt

  /** One loop wake: due plugins get `handle(tick(now))` (and `render()` on `true`); due retries run. */
  def wake(nowMs: Long): Unit =
    val (due, rest) = schedule.due(nowMs)
    schedule = rest
    due.flatMap(n => entries.find(_.spec.name == n)).foreach { e =>
      e.guest.filter(_.running).foreach { g =>
        g.tick(nowMs) match
          case Right(true)  => render(e, nowMs)
          case Right(false) => ()
          case Left(ev)     => feed(e, ev, nowMs)
      }
      if e.state.isInstanceOf[PluginState.Running] && e.guest.exists(_.running) then register(e, nowMs)
    }
    entries.foreach { e =>
      if PluginRun.retryAt(e.state).exists(_ <= nowMs) then feed(e, PluginEvent.RetryDue, nowMs)
    }

  /** `--plugin-renders`: `n` tick + render rounds on every running plugin, no panel. */
  def bench(n: Int, nowMs: () => Long): Unit =
    var i = 0
    while i < n do
      entries.foreach { e =>
        e.guest.filter(_.running).foreach { g =>
          val now = nowMs()
          g.tick(now) match
            case Right(_) => render(e, now)
            case Left(ev) => feed(e, ev, now)
        }
      }
      i += 1

  def close(): Unit =
    entries.foreach(_.guest.foreach(_.close()))
    host.foreach(_.close())

  private def register(e: Entry, nowMs: Long): Unit =
    val (next, warnings) = TickSchedule.register(schedule, e.spec.name, e.intervalMs, nowMs)
    schedule = next
    warnings.foreach(w => log(e.spec.name, w))

  /** Fresh store + instance + `init` + `poll-interval-ms`; `false` (event already fed) on failure. */
  private def restart(e: Entry, nowMs: Long): Boolean =
    e.guest match
      case None => false
      case Some(g) =>
        g.start() match
          case Right(raw) =>
            val (ms, warning) = PluginCli.clampInterval(e.spec.name, raw)
            warning.foreach(w => log(e.spec.name, w))
            e.intervalMs = ms
            register(e, nowMs)
            true
          case Left(ev) =>
            schedule = TickSchedule(schedule.next - e.spec.name)
            feed(e, ev, nowMs)
            false

  private def render(e: Entry, nowMs: Long): Unit =
    e.guest.filter(_.running).foreach { g =>
      g.render() match
        case Left(ev) => feed(e, ev, nowMs)
        case Right(v @ WitVal.Record(_)) =>
          val d = FrameDecoder.decode(v, max)
          e.renders += 1
          if logPlugins then
            log(e.spec.name, s"render ${d.draws.length} draws ${d.size.w}x${d.size.h}")
            d.warnings.foreach(w => log(e.spec.name, w))
          e.view = PluginView(e.spec.name, d.size, d.draws, e.spec.align)
          e.changed = true
          feed(e, PluginEvent.Rendered, nowMs)
        case Right(other) =>
          feed(e, PluginEvent.DecodeErr(s"frame: not a record ($other)"), nowMs)
    }

  /** One life-cycle step and its effects, in order; a failed restart ends the list (its own event was fed). */
  private def feed(e: Entry, ev: PluginEvent, nowMs: Long): Unit =
    val (next, effects) = PluginRun.step(e.spec, e.state, ev, nowMs)
    e.state = next
    next match
      case PluginState.Dead(_) =>
        e.guest.foreach(_.stop())
        schedule = TickSchedule(schedule.next - e.spec.name)
      case _ => ()
    def run(rest: List[PluginEffect]): Unit = rest match
      case Nil => ()
      case PluginEffect.Log(line) :: tail =>
        log(e.spec.name, line); run(tail)
      case PluginEffect.Placeholder :: tail =>
        e.view = PluginView.placeholder(e.spec.name, e.spec.align)
        e.changed = true
        run(tail)
      case PluginEffect.Restart :: tail =>
        if restart(e, nowMs) then run(tail)
      case PluginEffect.Render :: tail =>
        render(e, nowMs); run(tail)
    run(effects)

object PluginRuntime:

  /**
   * The host for `specs` (none needed — and no engine made — when the list
   * is empty). A host that cannot start leaves every plugin `Dead`; the bar
   * starts either way. `procfsAllow` is the effective policy's set for the
   * `procfs` import; no policy file means every file.
   */
  def apply(specs: List[PluginSpec], max: Size, logPlugins: Boolean, procfsAllow: Set[ProcFile] = ProcFile.values.toSet): PluginRuntime =
    val host =
      if specs.isEmpty then None
      else PluginHost.open() match
        case Right(h) => Some(h)
        case Left(err) =>
          Zone(stdio.fprintf(stdio.stderr, c"[strut] plugins: %s\n", toCString(err)))
          None
    new PluginRuntime(host, specs, max, logPlugins, procfsAllow)

  /**
   * The load gate in the shell: the grants' host paths resolved
   * (`realpath(3)`; a relative one is left for the policy to refuse), then
   * `PluginCli.admit` against the canonical `$XDG_RUNTIME_DIR` and `$HOME`.
   * `Right` is the spec with the resolved grants and the warnings to log.
   */
  def admit(spec: PluginSpec, imports: Seq[String]): Either[String, (PluginSpec, List[String])] =
    val resolved = if spec.tier == core.plugin.PluginTier.Pure then Right(Nil) else resolve(spec.preopen)
    for
      pre <- resolved
      granted = spec.copy(preopen = pre)
      ws  <- PluginCli.admit(granted, imports, envDir("XDG_RUNTIME_DIR"), envDir("HOME"))
    yield (granted, ws)

  /** Every grant's host path through `realpath(3)`; `Left` (as a refusal) names one that does not resolve. */
  def resolve(preopen: List[Preopen]): Either[String, List[Preopen]] =
    preopen.foldLeft[Either[String, List[Preopen]]](Right(Nil)) { (acc, p) =>
      acc.flatMap { done =>
        if !p.host.startsWith("/") then Right(done :+ p)
        else SysFile.realpath(p.host) match
          case Some(real) => Right(done :+ p.copy(host = real))
          case None       => Left(core.plugin.PluginCheck.refusedLine(s"${p.host}: does not resolve"))
      }
    }

  /** A directory from the environment, canonical when it resolves. */
  def envDir(name: String): Option[String] =
    sys.env.get(name).filter(_.nonEmpty).map(d => SysFile.realpath(d).getOrElse(d))

  def readFile(path: String): Either[String, Array[Byte]] =
    try Right(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)))
    catch case e: Exception => Left(s"cannot read $path: ${e.getMessage}")
