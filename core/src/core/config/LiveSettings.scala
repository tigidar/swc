package core.config

import com.github.plokhotnyuk.jsoniter_scala.core.*
import kyo.*

import scala.util.control.NonFatal

import core.layout.MasterStackConfig
import core.output.OutputConfig.Json
import core.state.{CompositorConfig, CompositorState, IdleHandler, ShellEffect}
import swc.ipc.Capability

/**
 * The hot-tunable keys of `/etc/swc/config.json` < `overrides.json`
 * — `idle.timeoutSeconds`, `idle.screenOffTimeoutSec`, `gamma`,
 * `layout.masterStack.ratio` / `.count`, `terminal`. The file is a frontend
 * of the control plane (design runtime-config-control-plane, Phase 2): a
 * reload applies a change through the same [[ShellEffect]]s the IPC commands
 * emit, with the same clamps.
 *
 * `None` = the key is absent (or its value was dropped with a warning): the
 * running value stays. Precedence at start-up: env var < system file <
 * overrides file.
 */
final case class LiveSettings(
    idleTimeoutMs: Option[Long] = None,
    screenOffTimeoutMs: Option[Long] = None,
    gamma: Option[Float] = None,
    masterRatio: Option[Double] = None,
    masterCount: Option[Int] = None,
    terminal: Option[String] = None
)

object LiveSettings:

  val empty: LiveSettings = LiveSettings()

  /** `GammaSet`'s clamp. */
  def clampGamma(g: Double): Float = Math.max(0.1f, Math.min(1.0f, g.toFloat))

  /** `TilingHandler.setMasterRatio`'s clamp. */
  def clampRatio(r: Double): Double = math.max(0.1, math.min(0.9, r))

  /** `TilingHandler.setMasterCount`'s clamp. */
  def clampCount(c: Long): Int = math.max(1L, math.min(Int.MaxValue.toLong, c)).toInt

  /**
   * The six keys, plus one warning per dropped value. Never throws: invalid
   * JSON gives [[empty]] and one warning. Missing or null sections and keys
   * are not warnings.
   */
  def parse(json: String): (LiveSettings, List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          val warnings = List.newBuilder[String]
          def section(fields: Map[String, Json], path: String): Map[String, Json] =
            fields.get(path.split('.').last) match
              case None | Some(Json.Null) => Map.empty
              case Some(Json.Obj(f))      => f
              case Some(j) =>
                warnings += s"config: $path ${Json.show(j)} is not an object; ignored"
                Map.empty
          def value[A](fields: Map[String, Json], path: String, expected: String)(f: PartialFunction[Json, A]): Option[A] =
            fields.get(path.split('.').last) match
              case None | Some(Json.Null) => None
              case Some(j) =>
                val r = f.lift(j)
                if r.isEmpty then warnings += s"config: $path ${Json.show(j)} is not $expected; ignored"
                r
          def seconds(n: BigDecimal): Long =
            if n > BigDecimal(Long.MaxValue) then Long.MaxValue
            else if n < BigDecimal(Long.MinValue) then Long.MinValue
            else n.toLong
          val idle = section(top, "idle")
          val stack = section(section(top, "layout"), "layout.masterStack")
          val settings = LiveSettings(
            idleTimeoutMs = value(idle, "idle.timeoutSeconds", "a whole number of seconds") {
              case Json.Num(n) if n.isWhole => IdleHandler.timeoutMs(seconds(n))
            },
            screenOffTimeoutMs = value(idle, "idle.screenOffTimeoutSec", "a whole number of seconds") {
              case Json.Num(n) if n.isWhole => IdleHandler.timeoutMs(seconds(n))
            },
            gamma = value(top, "gamma", "a number") { case Json.Num(n) => clampGamma(n.toDouble) },
            masterRatio = value(stack, "layout.masterStack.ratio", "a number") {
              case Json.Num(n) => clampRatio(n.toDouble)
            },
            masterCount = value(stack, "layout.masterStack.count", "a whole number") {
              case Json.Num(n) if n.isWhole => clampCount(seconds(n))
            },
            terminal = value(top, "terminal", "a non-empty command") {
              case Json.Str(s) if s.trim.nonEmpty => s
            }
          )
          (settings, warnings.result())
        case _ => (empty, List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (empty, List(s"config: invalid JSON (${e.getMessage}); ignored"))

  /** The running values these keys set. */
  final case class Running(
      idleTimeoutMs: Long,
      screenOffTimeoutMs: Long,
      gamma: Float,
      masterStack: MasterStackConfig,
      terminal: String
  )

  object Running:
    def of(cfg: CompositorConfig, state: CompositorState): Running =
      Running(cfg.idleTimeoutMs, cfg.screenOffTimeoutMs, state.gammaFactor, cfg.masterStack, cfg.terminalCmd)

  /** The running values after `loaded`: a present key wins. */
  def merge(running: Running, loaded: LiveSettings): Running =
    Running(
      idleTimeoutMs = loaded.idleTimeoutMs.getOrElse(running.idleTimeoutMs),
      screenOffTimeoutMs = loaded.screenOffTimeoutMs.getOrElse(running.screenOffTimeoutMs),
      gamma = loaded.gamma.getOrElse(running.gamma),
      masterStack = MasterStackConfig(
        loaded.masterRatio.getOrElse(running.masterStack.masterRatio),
        loaded.masterCount.getOrElse(running.masterStack.masterCount)),
      terminal = loaded.terminal.getOrElse(running.terminal)
    )

  private def secs(ms: Long): String = if ms <= 0 then "off" else s"${ms / 1000} s"

  /** Key name and rendered value of each field of `r`, in file order. */
  private def rendered(r: Running): List[(String, String)] = List(
    "idle.timeoutSeconds"      -> secs(r.idleTimeoutMs),
    "idle.screenOffTimeoutSec" -> secs(r.screenOffTimeoutMs),
    "gamma"                    -> r.gamma.toString,
    "layout.masterStack.ratio" -> r.masterStack.masterRatio.toString,
    "layout.masterStack.count" -> r.masterStack.masterCount.toString,
    "terminal"                 -> r.terminal
  )

  /** The keys `s` carries. */
  def keys(s: LiveSettings): Set[String] =
    Set(
      s.idleTimeoutMs.map(_ => "idle.timeoutSeconds"),
      s.screenOffTimeoutMs.map(_ => "idle.screenOffTimeoutSec"),
      s.gamma.map(_ => "gamma"),
      s.masterRatio.map(_ => "layout.masterStack.ratio"),
      s.masterCount.map(_ => "layout.masterStack.count"),
      s.terminal.map(_ => "terminal")
    ).flatten

  /**
   * The live keys a reload below `Privileged` takes from the system
   * file only — the two timeouts (their IPC setters are `Privileged`: `0`
   * disables the auto-lock) and `terminal` (exec on `Super+Return`).
   */
  val privilegedKeys: List[String] = List("idle.timeoutSeconds", "idle.screenOffTimeoutSec", "terminal")

  /**
   * What a reload at `granted` applies. `layered` = system file <
   * overrides file, `system` = the system file alone. At `Privileged`,
   * `layered` as is. Below it, the [[privilegedKeys]] come from `system`
   * (absent there: the running value stays), and the second element names,
   * in file order, each of them whose overrides value is thereby not applied.
   */
  def atTier(granted: Capability, running: Running, layered: LiveSettings, system: LiveSettings)
      : (LiveSettings, List[String]) =
    if granted.permits(Capability.Privileged) then (layered, Nil)
    else
      val capped = layered.copy(idleTimeoutMs = system.idleTimeoutMs,
        screenOffTimeoutMs = system.screenOffTimeoutMs, terminal = system.terminal)
      val wanted  = rendered(merge(running, layered)).toMap
      val applied = rendered(merge(running, capped)).toMap
      (capped, privilegedKeys.filter(k => wanted(k) != applied(k)))

  /** One `(key, old, new)` per key whose loaded value differs from the running one. */
  def changes(running: Running, loaded: LiveSettings): List[(String, String, String)] =
    rendered(running).zip(rendered(merge(running, loaded))).collect {
      case ((k, o), (_, n)) if o != n => (k, o, n)
    }

  /** The reload log line of one change. */
  def reloadLine(key: String, old: String, now: String): String =
    s"[compositor] reload-config: $key $old → $now"

  /**
   * The start-up log line of each key the file sets: its value and the file
   * it came from (`overridesKeys`: the keys the overrides file itself sets).
   */
  def bootLines(loaded: LiveSettings, overridesKeys: Set[String], systemPath: String, overridesPath: String)
      : List[String] =
    val present = keys(loaded)
    rendered(merge(Running(0L, 0L, 1.0f, MasterStackConfig.default, ""), loaded)).collect {
      case (k, v) if present(k) =>
        s"[compositor] config: $k $v (${if overridesKeys(k) then overridesPath else systemPath})"
    }

  /** Start-up: the file's keys over the env-seeded config. */
  def boot(cfg: CompositorConfig, loaded: LiveSettings): CompositorConfig =
    val m = merge(Running.of(cfg, CompositorState.empty), loaded)
    cfg.copy(idleTimeoutMs = m.idleTimeoutMs, screenOffTimeoutMs = m.screenOffTimeoutMs,
      masterStack = m.masterStack, terminalCmd = m.terminal)

  /**
   * The effects a reload emits for the timer and gamma keys: exactly what
   * `set-idle-timeout`, `set-screen-off-timeout` and `gamma-set` emit, and
   * only for a value that differs from the running one.
   */
  def effects(running: Running, loaded: LiveSettings): List[ShellEffect] =
    loaded.idleTimeoutMs.filter(_ != running.idleTimeoutMs).map(ShellEffect.SetIdleTimeout(_)).toList ++
      loaded.screenOffTimeoutMs.filter(_ != running.screenOffTimeoutMs).map(ShellEffect.SetScreenOffTimeout(_)) ++
      loaded.gamma.filter(_ != running.gamma).map(ShellEffect.SetGamma(_))

  /**
   * A workspace's master stack after the default moves from `old` to `now`.
   * Field by field: a field still equal to the old default follows the new
   * one; a field tuned away from it (`Super+H/L`, `Super+Shift+H/L`, IPC)
   * keeps its value.
   */
  def retarget(ws: MasterStackConfig, old: MasterStackConfig, now: MasterStackConfig): MasterStackConfig =
    MasterStackConfig(
      if ws.masterRatio == old.masterRatio then now.masterRatio else ws.masterRatio,
      if ws.masterCount == old.masterCount then now.masterCount else ws.masterCount)

  /**
   * The pure share of a reload: the [[effects]], the gamma factor in the
   * state (as `gamma-set` does), and every workspace's master stack
   * [[retarget]]ed, with a retile when the default moved. The shell sets
   * `CompositorConfig.masterStack` and `terminalCmd` itself.
   */
  def reload(running: Running, loaded: LiveSettings)(using Frame)
      : Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    val now = merge(running, loaded)
    val old = running.masterStack
    for
      s <- Var.get[CompositorState]
      outputs =
        if now.masterStack == old then s.outputs
        else s.outputs.map((oid, out) => oid -> out.copy(workspaces = out.workspaces.map((id, ws) =>
          id -> ws.copy(tilingConfig = retarget(ws.tilingConfig, old, now.masterStack)))))
      _ <- Var.set(s.copy(gammaFactor = now.gamma, outputs = outputs))
      _ <- Kyo.foreachDiscard(effects(running, loaded))(Emit.value(_))
      _ <- if now.masterStack != old then Emit.value(ShellEffect.Retile) else Kyo.unit
    yield ()
