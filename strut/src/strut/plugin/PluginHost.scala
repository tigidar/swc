package strut.plugin

import scala.collection.mutable
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.{stdio, stdlib, string}

import core.geometry.Size
import core.plugin.{PluginEvent, PluginSpec, PluginTier, PreopenPolicy, ProcFile, WitVal}
import core.resource.ResourceScope
import strut.ffi.{WasmKind, Wasmtime}
import strut.ffi.Wasmtime.*

/**
 * The running host of the WASM plugin design
 * (the wasm-plugin-host design, §3–§4) for the
 * `pure` tier, grown from `WasmSpike`.
 *
 * One `wasm_engine_t` per process with epoch interruption on, one ticker
 * thread bumping its epoch every [[EpochMs]] (0020's pthread in
 * `strut_wasm.c`), and a compile cache keyed by the file's SHA-256 that
 * lives as long as the host — a recycle re-instantiates, it never
 * recompiles. Every handle is paired with its delete in a
 * [[core.resource.ResourceScope]]; `close` releases them in reverse order.
 */
final class PluginHost private (val engine: Ptr[Byte], scope: ResourceScope):

  private val cache = mutable.Map.empty[String, Ptr[Byte]]

  /** The compiled component for `bytes`; compiled once per distinct file content. */
  def compile(bytes: Array[Byte]): Either[String, Ptr[Byte]] =
    val key = Sha256.hex(bytes)
    cache.get(key) match
      case Some(c) => Right(c)
      case None =>
        val out = stackalloc[Ptr[Byte]]()
        val err =
          if bytes.isEmpty then wasmtime_component_new(engine, null, 0.toCSize, out)
          else wasmtime_component_new(engine, bytes.at(0), bytes.length.toCSize, out)
        if err != null then Left(s"compile: ${PluginHost.message(err)}")
        else
          val c = scope.acquire(!out)(wasmtime_component_delete)
          cache(key) = c
          Right(c)

  def close(): Unit = scope.close()

object PluginHost:

  /** Ticker period (design §3: 10 ms epochs). */
  val EpochMs = 10

  /**
   * `wit/CHANGELOG.md` rule 3: every frozen package version the
   * host accepts, newest first. `0.2.0` only adds `procfs`, so `widget`'s
   * `frame`/`draw` layout — and [[ValReader]]'s decoding — is the same for both.
   */
  val Versions = List("0.2.0", "0.1.0")

  /** The `widget` export names, in lookup order (newest first). */
  val WidgetIfaces = Versions.map(v => s"strut:widget/widget@$v")
  val HostIfaces   = Versions.map(v => s"strut:widget/host@$v")

  /** The newest version's name — what a component exporting no `widget` at all is reported as missing. */
  val WidgetIface = WidgetIfaces.head

  /** `host.log` lines are cut at this many bytes. */
  val MaxLogBytes = 512

  def open(): Either[String, PluginHost] =
    ValReader.checkLayout() match
      case Some(err) => Left(err)
      case None =>
        val scope  = new ResourceScope
        val config = wasm_config_new()
        wasmtime_config_epoch_interruption_set(config, true)
        val engine = scope.acquire(wasm_engine_new_with_config(config))(wasm_engine_delete) // takes `config`
        if strut_wasm_epoch_ticker_start(engine, EpochMs) != 0 then
          scope.close()
          Left("epoch ticker thread did not start")
        else
          scope.onClose(strut_wasm_epoch_ticker_stop()) // joined before the engine is deleted
          Right(new PluginHost(engine, scope))

  /** Reads and deletes `err`, newlines folded so a trap is one log line. */
  def message(err: Ptr[Byte]): String =
    val vec = stackalloc[ByteVec]()
    wasmtime_error_message(err, vec)
    val data  = vec._2
    val bytes = new Array[Byte](vec._1.toInt)
    var i = 0
    while i < bytes.length do
      bytes(i) = data(i)
      i += 1
    wasm_byte_vec_delete(vec)
    wasmtime_error_delete(err)
    new String(bytes, "UTF-8").split('\n').map(_.trim).filter(_.nonEmpty).mkString(" | ")

  /** A failed guest call as a life-cycle event: the epoch trap is `interrupt`, the rest are traps. */
  def callFailure(err: Ptr[Byte]): PluginEvent =
    val msg = message(err)
    if msg.contains("interrupt") then PluginEvent.Deadline else PluginEvent.Trapped(msg)

  /** `host.log`: `data` is the plugin's NUL-terminated name, owned by its [[Guest]]. */
  private[plugin] val hostLog: HostFunc =
    (data: Ptr[Byte], _: Ptr[Byte], _: Ptr[Byte], args: Ptr[ComponentVal], nargs: CSize,
     _: Ptr[ComponentVal], _: CSize) =>
      if nargs.toInt >= 1 && args._1.toInt == WasmKind.String then
        val msg = args.at2.asInstanceOf[Ptr[ByteVec]]
        val n   = math.min(msg._1.toLong, MaxLogBytes.toLong).toInt
        stdio.fprintf(stdio.stderr, c"[plugin %s] %.*s\n", data, n, msg._2)
      null

  /**
   * A `readonly`/`net` guest's stdout and stderr write — both to
   * strut's stderr, `[plugin <name>] ` before each write, one trailing
   * newline folded. `data` is the plugin's NUL-terminated name.
   */
  private[plugin] val guestWrite: WasiWrite =
    (data: Ptr[Byte], buf: Ptr[Byte], len: CSize) =>
      val n0 = math.min(len.toLong, MaxLogBytes.toLong).toInt
      val n  = if n0 > 0 && buf(n0 - 1) == '\n'.toByte then n0 - 1 else n0
      stdio.fprintf(stdio.stderr, c"[plugin %s] %.*s\n", data, n, buf)
      len.toLong.toCSSize

/**
 * One plugin's guest side: its tier linker (kept for the plugin's life) and,
 * while started, a store + instance + the four export handles. The linker
 * (design §2): `pure` = `host` only; `readonly` = `host` +
 * wasip2, the store's WASI config holding exactly `spec.preopen`, read-only
 * ([[PreopenPolicy.FsMutable]]), no network; `net` = `readonly` + the
 * network grant + `wasi:http`. The WASI config has no args, no environment,
 * an empty stdin, and stdout/stderr go to strut's stderr as `[plugin <name>]`.
 * `spec.preopen` holds canonical, policy-checked paths (the caller's job).
 * [[stop]] drops the store (and so the instance); [[start]] builds a fresh
 * one — the design's recycle. Not thread-safe; main thread only.
 */
final class Guest(host: PluginHost, val spec: PluginSpec, component: Ptr[Byte], val max: Size,
                  procfsAllow: Set[ProcFile] = ProcFile.values.toSet):

  private val life = new ResourceScope
  private var inst: Option[ResourceScope] = None
  private var ctx: Ptr[Byte] = null

  private val nameC: CString = life.acquire {
    val bytes = spec.name.getBytes("UTF-8")
    val p = stdlib.malloc((bytes.length + 1).toCSize)
    var i = 0
    while i < bytes.length do
      p(i) = bytes(i)
      i += 1
    p(bytes.length) = 0.toByte
    p
  }(p => stdlib.free(p))

  private val instance = life.acquire(stdlib.malloc(sizeof[ComponentInstance]).asInstanceOf[Ptr[ComponentInstance]])(p => stdlib.free(p.asInstanceOf[Ptr[Byte]]))
  /** init, poll-interval-ms, handle, render — in that order. */
  private val funcs = life.acquire(stdlib.malloc(sizeof[ComponentFunc] * 4.toUSize).asInstanceOf[Ptr[ComponentFunc]])(p => stdlib.free(p.asInstanceOf[Ptr[Byte]]))
  private val vals  = life.acquire(stdlib.malloc(sizeof[ComponentVal] * 2.toUSize).asInstanceOf[Ptr[ComponentVal]])(p => stdlib.free(p.asInstanceOf[Ptr[Byte]]))

  /** The `procfs` callback's state — name, policy bits, logged bits; outlives the linker (acquired first). */
  private val procfsData = life.acquire(ProcfsImport.newData(nameC, procfsAllow))(ProcfsImport.freeData)

  /** The `widget` export this component carries, newest version first. */
  private val widgetIface: String = ComponentImports.widgetIface(component).getOrElse(PluginHost.WidgetIface)

  private val linker: Ptr[Byte] = life.acquire(wasmtime_component_linker_new(host.engine))(wasmtime_component_linker_delete)
  private val linkerErr: Option[String] =
    PluginHost.HostIfaces.foldLeft(Option.empty[String])((err, iface) => err.orElse(defineHost(iface)))
      .orElse(defineProcfs()).orElse(defineWasi())

  /** `max(1, budget_ms / 10)` epoch ticks, set before every guest call (instantiation included). */
  private def arm(): Unit =
    wasmtime_context_set_epoch_deadline(ctx, math.max(1L, spec.budgetMs.toLong / PluginHost.EpochMs).toULong)

  /**
   * The pure tier: `strut:widget/host@<v>` with `log`, nothing else — once
   * per accepted version (`iface`); a component that does not import it
   * links too.
   */
  private def defineHost(iface: String): Option[String] =
    val root = wasmtime_component_linker_root(linker)
    try
      val hostOut = stackalloc[Ptr[Byte]]()
      Zone:
        val err = wasmtime_component_linker_instance_add_instance(
          root, toCString(iface), iface.length.toCSize, hostOut)
        if err != null then Some(s"define $iface: ${PluginHost.message(err)}")
        else
          val h = !hostOut
          try
            val err2 = wasmtime_component_linker_instance_add_func(h, c"log", 3.toCSize, PluginHost.hostLog, nameC, null)
            if err2 != null then Some(s"define $iface#log: ${PluginHost.message(err2)}") else None
          finally wasmtime_component_linker_instance_delete(h)
    finally wasmtime_component_linker_instance_delete(root)

  /** `strut:widget/procfs@0.2.0` for `readonly`/`net` only — a pure guest has no name for it ([[core.plugin.TierPolicy]]). */
  private def defineProcfs(): Option[String] =
    if spec.tier == PluginTier.Pure then None
    else
      val root = wasmtime_component_linker_root(linker)
      try ProcfsImport.define(root, procfsData)
      finally wasmtime_component_linker_instance_delete(root)

  /** `readonly`/`net`: every WASI p2 interface (all or nothing — the tier boundary is `TierPolicy` at load); `net` adds `wasi:http`. */
  private def defineWasi(): Option[String] =
    def run(what: String, err: Ptr[Byte]): Option[String] =
      if err == null then None else Some(s"define $what: ${PluginHost.message(err)}")
    spec.tier match
      case PluginTier.Pure     => None
      case PluginTier.Readonly => run("wasip2", wasmtime_component_linker_add_wasip2(linker))
      case PluginTier.Net =>
        run("wasip2", wasmtime_component_linker_add_wasip2(linker))
          .orElse(run("wasi:http", wasmtime_component_linker_add_wasi_http(linker)))

  /** The store's WASI state for a `readonly`/`net` guest; `Some(reason)` when a grant cannot be opened. */
  private def configureWasi(): Option[String] =
    if spec.tier == PluginTier.Pure then None
    else
      val cfg = wasi_config_new()
      val bad = spec.preopen.find { p =>
        Zone(!wasi_config_preopen_dir(cfg, toCString(p.host), toCString(p.guest), PreopenPolicy.FsMutable))
      }
      bad match
        case Some(p) =>
          wasi_config_delete(cfg)
          Some(s"preopen ${p.host}: cannot open")
        case None =>
          if spec.tier == PluginTier.Net then
            wasi_config_inherit_network(cfg)
            wasi_config_allow_ip_name_lookup(cfg, true)
          wasi_config_set_stdout_custom(cfg, PluginHost.guestWrite, nameC, null)
          wasi_config_set_stderr_custom(cfg, PluginHost.guestWrite, nameC, null)
          val err = wasmtime_context_set_wasi(ctx, cfg) // takes `cfg`, even on error
          if err != null then Some(s"wasi: ${PluginHost.message(err)}")
          else
            if spec.tier == PluginTier.Net then wasmtime_context_set_wasi_http(ctx)
            None

  /**
   * New store → instantiate → `init(max)` → `poll-interval-ms`. `Right` is
   * the raw interval (an unsigned `u32`); `Left` the event to feed
   * `PluginLife` — the store is already dropped then.
   */
  def start(): Either[PluginEvent, Long] =
    stop()
    linkerErr match
      case Some(err) => Left(PluginEvent.InitErr(err))
      case None =>
        val s = new ResourceScope
        val store = s.acquire(wasmtime_store_new(host.engine, null, null))(wasmtime_store_delete)
        inst = Some(s)
        ctx = wasmtime_store_context(store)
        arm()
        val r = configureWasi() match
          case Some(why) => Left(PluginEvent.InitErr(why))
          case None =>
            val err = wasmtime_component_linker_instantiate(linker, ctx, component, instance)
            if err != null then Left(PluginEvent.InitErr(s"instantiate: ${PluginHost.message(err)}"))
            else lookupAll().toLeft(()).flatMap(_ => callInit()).flatMap(_ => callPollInterval())
        if r.isLeft then stop()
        r

  /** Drops store and instance; the linker and the compiled component stay. */
  def stop(): Unit =
    inst.foreach(_.close())
    inst = None
    ctx = null

  def running: Boolean = inst.nonEmpty

  /** `handle(tick(nowMs))`: whether the widget wants a render. */
  def tick(nowMs: Long): Either[PluginEvent, Boolean] =
    val args = vals
    val res  = vals + 1
    strut_wasm_val_tick(args, nowMs.toULong)
    zero(res)
    arm()
    val err = wasmtime_component_func_call(funcs + 2, ctx, args, 1.toCSize, res, 1.toCSize)
    wasmtime_component_val_delete(args)
    if err != null then Left(PluginHost.callFailure(err))
    else
      val v = ValReader.read(res)
      wasmtime_component_val_delete(res)
      v match
        case WitVal.Bool(b) => Right(b)
        case other          => Left(PluginEvent.DecodeErr(s"handle returned $other, expected bool"))

  /** `render()` read into the mirror; the result value is deleted before returning. */
  def render(): Either[PluginEvent, WitVal] =
    val res = vals + 1
    zero(res)
    arm()
    val err = wasmtime_component_func_call(funcs + 3, ctx, null, 0.toCSize, res, 1.toCSize)
    if err != null then Left(PluginHost.callFailure(err))
    else
      val v = ValReader.read(res)
      wasmtime_component_val_delete(res)
      Right(v)

  def close(): Unit =
    stop()
    life.close()

  private def zero(v: Ptr[ComponentVal]): Unit =
    string.memset(v.asInstanceOf[Ptr[Byte]], 0, sizeof[ComponentVal])

  private def callInit(): Either[PluginEvent, Unit] =
    val args = vals
    val res  = vals + 1
    strut_wasm_val_size_record(args, max.w.toUInt, max.h.toUInt)
    zero(res)
    arm()
    val err = wasmtime_component_func_call(funcs, ctx, args, 1.toCSize, res, 1.toCSize)
    wasmtime_component_val_delete(args)
    if err != null then Left(PluginHost.callFailure(err))
    else
      val of = res.asInstanceOf[Ptr[Byte]] + 8
      val r =
        if res._1.toInt != WasmKind.Result then Left(PluginEvent.DecodeErr(s"init returned kind ${res._1.toInt}, expected result"))
        else if (!of).toInt != 0 then Right(())
        else
          val payload = !(of + 8).asInstanceOf[Ptr[Ptr[ComponentVal]]]
          val msg = if payload == null then "" else ValReader.read(payload) match
            case WitVal.Str(b) => new String(b, "UTF-8")
            case other         => other.toString
          Left(PluginEvent.InitErr(s"init failed: $msg"))
      wasmtime_component_val_delete(res)
      r

  private def callPollInterval(): Either[PluginEvent, Long] =
    val res = vals + 1
    zero(res)
    arm()
    val err = wasmtime_component_func_call(funcs + 1, ctx, null, 0.toCSize, res, 1.toCSize)
    if err != null then Left(PluginHost.callFailure(err))
    else
      val v = ValReader.read(res)
      wasmtime_component_val_delete(res)
      v match
        case WitVal.U32(ms) => Right(ms)
        case other          => Left(PluginEvent.DecodeErr(s"poll-interval-ms returned $other, expected u32"))

  private def lookupAll(): Option[PluginEvent] =
    List("init", "poll-interval-ms", "handle", "render").zipWithIndex.collectFirst(Function.unlift { (fn, i) =>
      lookup(fn, funcs + i).map(PluginEvent.InitErr(_))
    })

  /** `<widgetIface>` → `<fn>` export index → `out`; both indices freed here. */
  private def lookup(fn: String, out: Ptr[ComponentFunc]): Option[String] = Zone:
    val iface = wasmtime_component_get_export_index(component, null, toCString(widgetIface), widgetIface.length.toCSize)
    if iface == null then Some(s"no export $widgetIface")
    else
      try
        val idx = wasmtime_component_get_export_index(component, iface, toCString(fn), fn.length.toCSize)
        if idx == null then Some(s"no export $widgetIface#$fn")
        else
          try
            if wasmtime_component_instance_get_func(instance, ctx, idx, out) then None
            else Some(s"$widgetIface#$fn is not a function")
          finally wasmtime_component_export_index_delete(idx)
      finally wasmtime_component_export_index_delete(iface)
